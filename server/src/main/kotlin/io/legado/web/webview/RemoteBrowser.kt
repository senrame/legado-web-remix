package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 远程浏览器：书源要打开网页让用户操作（java.startBrowserAwait 等，如网站的人机验证、登录页）时，
 * 在外部浏览器（“系统设置”中的浏览器调试地址）里打开真实的网页，把画面实时推给用户，用户的点击、滚动、输入再传回浏览器。
 *
 * 与 App 的内置浏览器相同：网页在真正的网站域名下打开，完成后网页写入的 Cookie 保存到服务器，书源随后的请求可以直接使用。
 * 每个网页都在新的浏览器上下文（相当于无痕窗口）中打开，用完销毁，不会在那个浏览器里留下数据。
 *
 * @param cdp 浏览器的调试地址（如 http://browser:9222；后台设置修改后立即生效，下次打开网页时重新连接）
 * @param contexts 记录创建的浏览器上下文，服务被强制结束后下次连接时清理
 */
class RemoteBrowserManager(
    private val cdp: () -> String?,
    private val contexts: BrowserContexts,
    private val queue: BrowserTaskQueue = BrowserTaskQueue(),
    private val browserConnection: BrowserConnection = BrowserConnection(cdp, contexts),
    private val usingCloak: Boolean = false,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 打开网页前检查浏览器能否连接（在脚本线程中调用）：已有可用的连接时直接通过；
     * 连不上时返回原因，由调用方提示“浏览器有问题”，避免打开网页后才报连接超时，分不清是网页还是浏览器的问题
     */
    fun checkReachable(): String? = browserConnection.checkReachable()

    /** 打开的网页（按浏览器上下文）：每个网页独占一个上下文，上下文里出现的其他标签页就是它弹出的 */
    private fun onBrowserEvent(contextId: String, session: RemoteSession, method: String, params: JsonObject) {
        if (method != "Target.targetCreated" && method != "Target.targetInfoChanged") return
        val info = params.getAsJsonObject("targetInfo") ?: return
        if (info.get("type")?.asString != "page") return
        if (info.get("browserContextId")?.asString != contextId) return
        session.onPopup(info.get("targetId").asString, info.get("url")?.asString.orEmpty())
    }

    // ---------------- 排队：同一时间只打开一个网页 ----------------

    /**
     * 排队等候打开网页（在脚本线程中阻塞）：轮到时返回 true，用完后必须调用 [release]；
     * [cancelled] 返回 true（请求取消、用户关闭弹窗）时放弃排队并返回 false
     */
    fun acquire(token: String, cancelled: () -> Boolean): Boolean {
        return queue.acquire(token, cancelled)
    }

    fun release() {
        queue.release()
    }

    /** 排在第几位（1 表示下一个），不在排队中时为 0 */
    fun queuePosition(token: String) = queue.position(token)

    /** 打开网页的请求 */
    data class OpenRequest(
        val method: String,
        val url: String,
        val body: ByteArray? = null,
        val contentType: String? = null,
        /** 书源的请求头（其中的 User-Agent 不使用，浏览器用自己的） */
        val headers: Map<String, String> = emptyMap(),
        /** 该网站已有的 Cookie（a=1; b=2） */
        val cookie: String? = null,
        /** 书源地址：网页只能在书源和打开的网页所在的网站（含子域名）内跳转，见 [SiteScope] */
        val sourceUrl: String? = null,
        /** 书源使用的代理（与书源的 HTTP 请求同一出口，cf_clearance 才有效）；账号密码通过 Fetch.authRequired 提供 */
        val proxyServer: String? = null,
        val proxyUser: String? = null,
        val proxyPass: String? = null,
        /** 管理员代理只能用于的网站，其他网站的请求被拦掉；null = 不限制 */
        val proxySites: List<String>? = null,
    )

    suspend fun open(req: OpenRequest): RemoteSession {
        val scopedAdminProxy = req.proxyServer != null && req.proxySites != null &&
            io.legado.web.security.ProxyResolver.allowsInBrowser(req.proxySites, req.url)
        val urlAllowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (scopedAdminProxy) NetworkGuard.browserRequestAllowedViaScopedProxy(req.url)
            else NetworkGuard.browserRequestAllowed(req.url)
        }
        if (!urlAllowed) {
            throw io.legado.app.exception.NoStackTraceException("浏览器请求被阻止")
        }
        if (req.proxyServer != null && !req.proxyServer.startsWith("http") && !req.proxyUser.isNullOrEmpty()) {
            throw io.legado.app.exception.NoStackTraceException("浏览器不支持带账号密码的 SOCKS 代理，请改用 HTTP 代理")
        }
        // 书源规则可以自己写代理：与书源的 HTTP 请求相同，不允许代理指向本机和内网
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            req.proxyServer?.let(NetworkGuard::checkBrowserProxy)
        }
        val (conn, addr) = browserConnection.acquire()
        var contextId: String? = null
        var session: RemoteSession? = null
        try {
            val id = contexts.create(addr, conn, JsonObject().apply {
                addProperty("disposeOnDetach", true)
                req.proxyServer?.let {
                    addProperty("proxyServer", it)
                    addProperty("proxyBypassList", "<-loopback>")
                }
            })
            contextId = id
            // 远程浏览器里不下载文件（网页的“下载 App”等）
            try {
                conn.send("Browser.setDownloadBehavior", JsonObject().apply {
                    addProperty("behavior", "deny")
                    addProperty("browserContextId", id)
                })
            } catch (_: CdpWebViewProvider.CdpCommandException) {
            }
            val targetId = conn.send("Target.createTarget", JsonObject().apply {
                addProperty("url", "about:blank")
                addProperty("browserContextId", id)
            }).get("targetId").asString
            val sessionId = conn.send("Target.attachToTarget", JsonObject().apply {
                addProperty("targetId", targetId)
                addProperty("flatten", true)
            }).get("sessionId").asString
            val browserListener: (String, JsonObject) -> Unit = { method, params ->
                session?.let { onBrowserEvent(id, it, method, params) }
            }
            val opened = RemoteSession(conn, targetId, sessionId, req, scope, usingCloak = usingCloak) {
                conn.removeListener("", browserListener)
                try { contexts.dispose(addr, conn, id) }
                finally { browserConnection.release() }
            }
            session = opened
            conn.addListener("", browserListener)
            opened.start()
            return opened
        } catch (e: Exception) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (session != null) session.close()
                else {
                    try {
                        contextId?.let { contexts.dispose(addr, conn, it) }
                    } finally { browserConnection.release() }
                }
            }
            throw e
        }
    }

    override fun close() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        browserConnection.close()
    }
}

/**
 * 注入到网页的脚本：在新标签页打开的链接（target=_blank、<base target>）、表单和 window.open 改为在当前页打开。
 * 只处理主页面；指向页面里某个内嵌框架的 target 不改
 */
private const val SAME_TAB_JS = """(() => {
  if (window.top !== window) return;
  const sameTab = (t) => {
    if (!t || /^_(self|top|parent)$/i.test(t)) return false;
    if (/^_blank$/i.test(t)) return true;
    // 命名的目标：页面里有同名的框架时是在框架里打开，不改
    return !document.querySelector('iframe[name="' + CSS.escape(t) + '"],frame[name="' + CSS.escape(t) + '"]');
  };
  const baseTarget = () => (document.querySelector('base[target]') || {}).target || '';
  const fix = (el) => { if (el && sameTab(el.getAttribute('target') || baseTarget())) el.setAttribute('target', '_self'); };
  document.addEventListener('click', (e) => fix(e.target && e.target.closest && e.target.closest('a[href],area[href]')), true);
  document.addEventListener('submit', (e) => fix(e.target), true);
  window.open = function (url) {
    if (url != null && String(url) !== '') {
      try { location.href = new URL(String(url), location.href).href; } catch (err) {}
    }
    return window;
  };
})();"""

/**
 * 注入到网页（含内嵌框架）的脚本：拦下打开 App 的链接（如 dragon1967://、intent://）。
 * 浏览器打开这类链接时会弹出“要打开此应用吗”的确认框，确认框挡住整个网页，之后点击、滚动都传不进网页；
 * 这类链接也不经过请求拦截。用 Navigation API 在跳转前取消（服务器从 Page.frameScheduledNavigation 得知并转告用户）
 */
private const val APP_LINK_JS = """(() => {
  if (!window.navigation) return;
  navigation.addEventListener('navigate', (e) => {
    const url = e.destination && e.destination.url;
    if (!url || /^(https?|about|data|blob|javascript):/i.test(url) || !e.cancelable) return;
    e.preventDefault();
  });
})();"""

/** 一个打开的远程网页 */
class RemoteSession internal constructor(
    private val conn: CdpWebViewProvider.CdpConnection,
    private val targetId: String,
    private val sessionId: String,
    private val req: RemoteBrowserManager.OpenRequest,
    parentScope: CoroutineScope,
    private val usingCloak: Boolean = false,
    /** 网页销毁后（从记录中移除） */
    private val dispose: suspend () -> Unit,
) {
    /** 一帧画面：JPEG（Base64）；width / height 为网页视口的 CSS 像素（点击坐标按它换算） */
    data class Frame(val data: String, val width: Double, val height: Double, val offsetTop: Double)

    /** 最新的一帧（推送慢时只保留最新的，不积压） */
    val frames = MutableStateFlow<Frame?>(null)

    /** 其他通知：地址变化、网页弹出的对话框等（推给所有正在看画面的连接，如同一用户的多个标签页） */
    val events = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 64)

    @Volatile
    var currentUrl: String = req.url
        private set

    private val closed = AtomicBoolean(false)
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    internal val isClosed: Boolean get() = closed.get()
    private val closedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
    val engine: String get() = if (usingCloak) "cloak" else "chromium"
    @Volatile var challenge = false
        private set
    @Volatile var everChallenged = false
        private set
    @Volatile var verifiedHint = false
        private set

    /** 等到网页关闭（用户完成、取消或等待超时） */
    suspend fun awaitClosed() = closedSignal.await()
    /** 画面区域的大小（CSS 像素，打开时和弹窗大小变化时由前端告知）：手机版的视口就是它 */
    private var viewport = 412 to 860

    /**
     * 电脑版：视口按电脑屏幕的宽度（[DESKTOP_WIDTH]）排版、关闭手机模式和触摸模拟，画面按比例缩小显示。
     * 只有电脑版的网页（没有适配手机）在手机视口里会被截断或缩得很小，点不到；识别到时自动切换。
     * Cloak 默认以桌面原生窗口启动，不施加 DevTools 手机视口/触摸模拟，避免破坏 Cloak 桌面指纹一致性。
     */
    @Volatile
    var desktop = usingCloak
        private set

    /** 用户手动切换过或 Cloak 默认桌面模式：不再自动切换 */
    @Volatile
    private var modeLocked = usingCloak

    private companion object {
        const val DESKTOP_WIDTH = 1280
        const val CLOAK_DESKTOP_HEIGHT = 800
        private val SKIPPED_EXTRA_HEADERS = setOf(
            "user-agent", "cookie", "content-type", "content-length", "host",
            "accept-encoding", "connection", "referer", "origin", "accept",
            "accept-language", "upgrade-insecure-requests", "dnt",
            "x-requested-with", "keep-alive", "transfer-encoding", "te",
            "proxy-authorization", "cookiejar", "proxy",
        )

        internal fun isSkippedExtraHeader(name: String): Boolean {
            val k = name.trim().lowercase()
            return k.isEmpty() || k in SKIPPED_EXTRA_HEADERS || k.startsWith("sec-") || k.startsWith("proxy-")
        }

        /** 识别电脑版网页：没有声明适配手机（viewport 的 width=device-width），或页面内容明显比视口宽 */
        const val DETECT_DESKTOP_JS = """(() => {
  if (!document.body || !document.body.children.length) return false;
  const m = document.querySelector('meta[name="viewport" i]');
  const fits = !!m && /width\s*=\s*device-width/i.test(m.content || '');
  return !fits || document.documentElement.scrollWidth > window.innerWidth * 1.15;
})()"""
    }

    /** 当前模式下网页视口的大小（电脑版的高度按画面区域的比例） */
    private fun metrics(): Pair<Int, Int> {
        val (w, h) = viewport
        return if (desktop) DESKTOP_WIDTH to (DESKTOP_WIDTH * h / w).coerceIn(600, 2400) else w to h
    }

    private suspend fun cmd(method: String, params: JsonObject = JsonObject()) = conn.send(method, params, sessionId)
    private fun cmdAsync(method: String, params: JsonObject = JsonObject()) = conn.sendAsync(method, params, sessionId)

    private val listener: (String, JsonObject) -> Unit = { method, params -> onEvent(method, params) }

    /**
     * 网页只能在书源的网站内跳转（防止点了外链去浏览其他网站）：书源地址和打开的网页所在的可注册域名及其子域名。
     * 只限制主页面的跳转；网页加载的图片、脚本、接口和内嵌框架（如人机验证）不限制
     */
    private val siteScope = SiteScope(listOf(req.sourceUrl, req.url))

    /** 第一个页面请求要换成 POST（书源格式的网址带 method / body 时） */
    private val firstDocument = AtomicBoolean(true)

    internal suspend fun start() {
        conn.addListener(sessionId, listener)
        cmd("Page.enable")
        cmd("Network.enable")
        // 新建的标签页在后台、没有焦点：点击输入框后打字没有反应。让网页始终认为自己有焦点
        runCatching { cmd("Page.bringToFront") }
        runCatching { cmd("Emulation.setFocusEmulationEnabled", JsonObject().apply { addProperty("enabled", true) }) }
        val headers = req.headers.toMutableMap()
        // Referer 只用于第一次打开页面。全局覆盖会连验证码服务（challenges.cloudflare.com）的请求一起改掉，验证框就不出现
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            ?.takeIf { it.startsWith("http", true) }
        if (!usingCloak) {
            // 由浏览器自己生成的请求头不要覆盖；Cloak 模式完全保留浏览器原生请求头，避免污染第三方验证码接口
            headers.keys.removeIf(::isSkippedExtraHeader)
            // User-Agent 不用书源的，始终用浏览器自己的（与浏览器的其他特征一致）
            if (headers.isNotEmpty()) {
                cmd("Network.setExtraHTTPHeaders", JsonObject().apply {
                    add("headers", JsonObject().apply { headers.forEach { (k, v) -> addProperty(k, v) } })
                })
            }
        }
        if (usingCloak) {
            ensureDesktopWindowBounds()
        } else {
            applyViewport()
        }
        setCookies()
        if (!usingCloak) {
            // 画面里只有一个标签页：链接、表单、window.open 要在新标签页打开的，改为在当前页打开。
            // Cloak 模式禁止向主世界和验证码 iframe 注入脚本（避免覆盖原生 window.open 触发风控拦截），
            // 新标签页仍由后端 Target.targetCreated -> onPopup 兜底接管。
            runCatching { cmd("Page.addScriptToEvaluateOnNewDocument", JsonObject().apply { addProperty("source", SAME_TAB_JS) }) }
            runCatching { cmd("Page.addScriptToEvaluateOnNewDocument", JsonObject().apply { addProperty("source", APP_LINK_JS) }) }
        }
        // 拦截请求：第一个页面请求按书源的方式发（POST）；主页面跳转限制在书源的网站内；其余请求做内网防护检查
        cmd("Fetch.enable", JsonObject().apply {
            add("patterns", JsonArray().apply { add(JsonObject().apply { addProperty("urlPattern", "*") }) })
            if (!req.proxyUser.isNullOrEmpty()) addProperty("handleAuthRequests", true)
        })
        startScreencast()
        cmd("Page.navigate", JsonObject().apply {
            addProperty("url", req.url)
            referer?.let { addProperty("referrer", it) }
        })
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                conn.disconnected.await()
            } finally {
                if (!closed.get()) withContext(NonCancellable) { close() }
            }
        }
    }

    /**
     * Cloak 桌面模式下仅调整真实的操作系统窗口（不触发 DevTools 视口模拟，保持 outerWidth >= innerWidth）。
     * 将窗口定为适中的桌面尺寸（1280×800，且不超过当前屏幕可用宽高），
     * 既确保 innerHeight >= 600 与主流桌面分辨率一致，也避免超宽屏在手机上缩得过小。
     */
    private suspend fun ensureDesktopWindowBounds() {
        runCatching {
            val info = conn.send("Browser.getWindowForTarget", JsonObject().apply {
                addProperty("targetId", targetId)
            })
            val windowId = info.get("windowId")?.asInt ?: return
            val bounds = info.getAsJsonObject("bounds")
            val state = bounds?.get("windowState")?.asString.orEmpty()
            val width = bounds?.get("width")?.asInt ?: 0
            val height = bounds?.get("height")?.asInt ?: 0
            val targetW = if (width in 1024 until DESKTOP_WIDTH) width else DESKTOP_WIDTH
            val targetH = if (height in 640 until CLOAK_DESKTOP_HEIGHT) height else CLOAK_DESKTOP_HEIGHT
            if (state == "normal" && width == targetW && height == targetH) return
            if (state != "normal" && state.isNotEmpty()) {
                conn.send("Browser.setWindowBounds", JsonObject().apply {
                    addProperty("windowId", windowId)
                    add("bounds", JsonObject().apply { addProperty("windowState", "normal") })
                })
            }
            conn.send("Browser.setWindowBounds", JsonObject().apply {
                addProperty("windowId", windowId)
                add("bounds", JsonObject().apply {
                    addProperty("width", targetW)
                    addProperty("height", targetH)
                })
            })
        }
    }

    private suspend fun applyViewport() {
        val (w, h) = metrics()
        cmd("Emulation.setDeviceMetricsOverride", JsonObject().apply {
            addProperty("width", w)
            addProperty("height", h)
            // 手机版 2 倍像素密度：网页按手机屏幕处理（画面本身由 screencast 按视口大小输出）
            addProperty("deviceScaleFactor", if (desktop) 1 else 2)
            addProperty("mobile", !desktop)
        })
        // 手机版模拟触摸屏：网页按触摸设备处理（navigator.maxTouchPoints、pointer: coarse）
        runCatching {
            cmd("Emulation.setTouchEmulationEnabled", JsonObject().apply {
                addProperty("enabled", !desktop)
                addProperty("maxTouchPoints", 5)
            })
        }
    }

    /** 切换手机版 / 电脑版：重新排版并重新加载网页（很多网站按加载时的屏幕决定版式） */
    private suspend fun setDesktop(on: Boolean, auto: Boolean = false) {
        if (usingCloak && !on) {
            // Cloak 绑定桌面浏览器指纹，禁止切换手机模拟（会改写 mobile/touch 导致反爬验证死循环）
            desktop = true
            events.tryEmit("mode" to "desktop")
            return
        }
        if (desktop == on) return
        desktop = on
        if (usingCloak && on) {
            runCatching { cmd("Emulation.clearDeviceMetricsOverride") }
            runCatching {
                cmd("Emulation.setTouchEmulationEnabled", JsonObject().apply {
                    addProperty("enabled", false)
                })
            }
            ensureDesktopWindowBounds()
        } else {
            applyViewport()
        }
        startScreencast()
        events.tryEmit("mode" to if (on) "desktop" else "mobile")
        if (auto) events.tryEmit("auto" to "desktop")
        cmd("Page.reload")
    }

    /** 网页加载完：手机版下识别到电脑版网页时自动切换到电脑版 */
    private fun detectDesktop() {
        if (usingCloak || desktop || modeLocked || !currentUrl.startsWith("http", true)) return
        scope.launch {
            if (desktop || modeLocked) return@launch
            val isDesktopPage = runCatching { evaluate(DETECT_DESKTOP_JS) }.getOrNull() == "true"
            if (isDesktopPage && !desktop && !modeLocked && !closed.get()) {
                runCatching { setDesktop(true, auto = true) }
            }
        }
    }

    @Volatile
    private var screencasting = false

    /**
     * 开始（或按新的大小重新开始）推送画面：浏览器合成画面时直接推送 screencast 帧（JPEG），
     * 推给用户时只保留最新的一帧，不积压
     */
    /** 调整大小、切换电脑版可能同时重新开始推送：依次执行（否则浏览器报 Screencast is already active） */
    private val screencastLock = Mutex()

    private suspend fun startScreencast() = screencastLock.withLock {
        if (screencasting) runCatching { cmd("Page.stopScreencast") }
        // 画面不超过画面区域的 2 倍像素（电脑版的视口很大，按原尺寸推送太占流量）
        val (w, h) = viewport
        val (maxW, maxH) = if (usingCloak && desktop) {
            maxOf(w * 2, DESKTOP_WIDTH).coerceAtMost(1920) to maxOf(h * 2, 900).coerceAtMost(1440)
        } else {
            val (mw, mh) = metrics()
            minOf(mw, w * 2) to minOf(mh, h * 2)
        }
        cmd("Page.startScreencast", JsonObject().apply {
            addProperty("format", "jpeg")
            addProperty("quality", 80)
            addProperty("maxWidth", maxW)
            addProperty("maxHeight", maxH)
            addProperty("everyNthFrame", 1)
        })
        screencasting = true
    }

    private suspend fun setCookies() {
        val cookie = req.cookie?.takeIf { it.isNotBlank() } ?: return
        val cookies = JsonArray()
        cookie.split(';').mapNotNull { c ->
            val kv = c.split('=', limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) kv[0].trim() to kv[1].trim() else null
        }.forEach { (k, v) ->
            cookies.add(JsonObject().apply {
                addProperty("name", k)
                addProperty("value", v)
                addProperty("url", req.url)
            })
        }
        if (cookies.size() > 0) cmd("Network.setCookies", JsonObject().apply { add("cookies", cookies) })
    }

    private fun onEvent(method: String, params: JsonObject) {
        when (method) {
            "Network.responseReceived" -> {
                if (params.get("type")?.asString == "Document" && params.get("frameId")?.asString == targetId) {
                    val response = params.getAsJsonObject("response")
                    val status = response?.get("status")?.asInt ?: 0
                    val isChallenge = cloakSwitchStatus(status) || hasChallengeHeader(response?.getAsJsonObject("headers"))
                    challenge = isChallenge
                    if (isChallenge) {
                        everChallenged = true
                        if (verifiedHint) {
                            verifiedHint = false
                            events.tryEmit("verified" to "")
                        }
                    } else if (everChallenged && status in 200..399 && !verifiedHint) {
                        verifiedHint = true
                        events.tryEmit("verified" to "1")
                    }
                    events.tryEmit("challenge" to if (isChallenge) status.toString() else "")
                }
            }
            "Page.screencastFrame" -> {
                cmdAsync("Page.screencastFrameAck", JsonObject().apply { addProperty("sessionId", params.get("sessionId").asInt) })
                val meta = params.getAsJsonObject("metadata")
                frames.value = Frame(
                    params.get("data").asString,
                    meta.get("deviceWidth").asDouble,
                    meta.get("deviceHeight").asDouble,
                    meta.get("offsetTop")?.asDouble ?: 0.0,
                )
            }
            "Page.loadEventFired" -> detectDesktop()
            "Page.frameNavigated" -> {
                val frame = params.getAsJsonObject("frame")
                if (frame != null && !frame.has("parentId")) {
                    currentUrl = frame.get("url").asString
                    events.tryEmit("url" to currentUrl)
                }
            }
            // 网页的 alert / confirm：转告用户并自动确认（否则网页会一直卡住）
            "Page.javascriptDialogOpening" -> {
                events.tryEmit("dialog" to (params.get("message")?.asString ?: ""))
                cmdAsync("Page.handleJavaScriptDialog", JsonObject().apply { addProperty("accept", true) })
            }
            "Fetch.requestPaused" -> onRequestPaused(params)
            // 只给代理的认证提供账号密码，网站自己的 HTTP 认证取消
            "Fetch.authRequired" -> {
                val isProxy = params.getAsJsonObject("authChallenge")?.get("source")?.asString == "Proxy"
                cmdAsync("Fetch.continueWithAuth", JsonObject().apply {
                    addProperty("requestId", params.get("requestId").asString)
                    add("authChallengeResponse", JsonObject().apply {
                        if (isProxy && !req.proxyUser.isNullOrEmpty()) {
                            addProperty("response", "ProvideCredentials")
                            addProperty("username", req.proxyUser)
                            addProperty("password", req.proxyPass.orEmpty())
                        } else {
                            addProperty("response", "CancelAuth")
                        }
                    })
                })
            }
            // 网页想打开 App（已被注入的脚本取消）：告诉用户，只显示协议名。同一个协议短时间内只提示一次
            "Page.frameScheduledNavigation", "Page.frameRequestedNavigation" -> {
                val scheme = params.get("url")?.asString.orEmpty().substringBefore(':', "").lowercase()
                if (scheme.isNotEmpty() && scheme !in webSchemes) {
                    val now = System.currentTimeMillis()
                    if (scheme != lastApp.first || now - lastApp.second > 3000) {
                        lastApp = scheme to now
                        events.tryEmit("app" to scheme)
                    }
                }
            }
        }
    }

    /** 网页本身的协议，其他协议（dragon1967:、intent: 等）是打开 App */
    private val webSchemes = setOf("http", "https", "about", "data", "blob", "javascript", "file", "chrome-error")

    @Volatile
    private var lastApp = "" to 0L

    /** 已处理的弹出标签页 */
    private val popups = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 网页弹出了新标签页（注入的脚本没拦住的，如内嵌框架里的链接）：关掉它，改为在当前页打开它的网址。
     * 新标签页没有请求拦截，不能让它留着（不受网站范围和内网防护的限制）。
     * 刚创建时网址可能还是空白，等网址出来再处理；一直没有网址的 2 秒后直接关掉
     */
    internal fun onPopup(popupId: String, url: String) {
        if (popupId == targetId || closed.get() || popupId in popups) return
        val real = url.startsWith("http", true)
        if (!real) {
            scope.launch {
                kotlinx.coroutines.delay(2000)
                if (popups.add(popupId)) closeTarget(popupId)
            }
            return
        }
        if (!popups.add(popupId)) return
        closeTarget(popupId)
        // 当前页打开：跳转同样受网站范围限制（不允许时提示已阻止）
        cmdAsync("Page.navigate", JsonObject().apply { addProperty("url", url) })
    }

    private fun closeTarget(id: String) {
        conn.sendAsync("Target.closeTarget", JsonObject().apply { addProperty("targetId", id) })
    }

    private fun onRequestPaused(params: JsonObject) {
        val requestId = params.get("requestId").asString
        val request = params.getAsJsonObject("request")
        val reqUrl = request?.get("url")?.asString.orEmpty()
        val isDocument = params.get("resourceType")?.asString == "Document"
        if (isDocument && req.method == "POST" && firstDocument.compareAndSet(true, false)) {
            val headers = JsonArray()
            request?.getAsJsonObject("headers")?.entrySet()?.forEach { (k, v) ->
                if (!k.equals("Content-Type", true)) headers.add(JsonObject().apply { addProperty("name", k); addProperty("value", v.asString) })
            }
            headers.add(JsonObject().apply { addProperty("name", "Content-Type"); addProperty("value", req.contentType ?: "application/x-www-form-urlencoded") })
            cmdAsync("Fetch.continueRequest", JsonObject().apply {
                addProperty("requestId", requestId)
                addProperty("method", "POST")
                addProperty("postData", Base64.getEncoder().encodeToString(req.body ?: ByteArray(0)))
                add("headers", headers)
            })
            return
        }
        if (isDocument) firstDocument.set(false)
        // 页面目标的主框架 id 就是 targetId；内嵌框架的跳转不限制
        if (isDocument && params.get("frameId")?.asString == targetId && !siteScope.allows(reqUrl)) {
            // Aborted：放弃这次跳转，停留在当前网页（其他错误原因会显示浏览器的错误页）
            cmdAsync("Fetch.failRequest", JsonObject().apply {
                addProperty("requestId", requestId)
                addProperty("errorReason", "Aborted")
            })
            events.tryEmit("blocked" to (runCatching { java.net.URI(reqUrl).host }.getOrNull() ?: reqUrl))
            return
        }
        if (!io.legado.web.security.ProxyResolver.allowsInBrowser(req.proxySites, reqUrl)) {
            cmdAsync("Fetch.failRequest", JsonObject().apply {
                addProperty("requestId", requestId)
                addProperty("errorReason", "AccessDenied")
            })
            return
        }
        if (!NetworkGuard.isEnabled) {
            cmdAsync("Fetch.continueRequest", JsonObject().apply { addProperty("requestId", requestId) })
            return
        }
        // 内网防护：网页里的请求目标是本机或内网地址时让它失败（解析域名不能在 CDP 消息线程里阻塞）
        val scopedAdminProxy = req.proxyServer != null && req.proxySites != null
        scope.launch {
            val allowed = if (scopedAdminProxy) {
                NetworkGuard.browserRequestAllowedViaScopedProxy(reqUrl)
            } else {
                NetworkGuard.browserRequestAllowed(reqUrl)
            }
            if (!allowed) {
                cmdAsync("Fetch.failRequest", JsonObject().apply {
                    addProperty("requestId", requestId)
                    addProperty("errorReason", "AccessDenied")
                })
            } else {
                cmdAsync("Fetch.continueRequest", JsonObject().apply { addProperty("requestId", requestId) })
            }
        }
    }

    // ---------------- 用户操作 ----------------

    /** 用户的操作（坐标为网页视口的 CSS 像素） */
    data class Input(
        /** mouse / wheel / text / key / back / forward / reload / resize / viewMode */
        val type: String = "",
        /** mouse：down / up / move；viewMode：desktop / mobile */
        val action: String = "",
        val x: Double = 0.0,
        val y: Double = 0.0,
        val dx: Double = 0.0,
        val dy: Double = 0.0,
        val text: String = "",
        val key: String = "",
        val code: String = "",
        val keyCode: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
    )

    /**
     * 转发操作：点击、滚动、按键只发送不等回复（按顺序发出，浏览器按顺序执行）。
     * 等回复的话，某个操作卡住（如点击后网页跳转被拦下）时后面的操作都会排在它后面，看起来网页操作不了
     */
    suspend fun input(e: Input) {
        if (closed.get()) return
        when (e.type) {
            "mouse" -> {
                val type = when (e.action) {
                    "down" -> "mousePressed"
                    "up" -> "mouseReleased"
                    else -> "mouseMoved"
                }
                cmdAsync("Input.dispatchMouseEvent", JsonObject().apply {
                    addProperty("type", type)
                    addProperty("x", e.x)
                    addProperty("y", e.y)
                    addProperty("button", if (type == "mouseMoved") "none" else "left")
                    if (type != "mouseMoved") addProperty("clickCount", 1)
                })
            }
            "wheel" -> cmdAsync("Input.dispatchMouseEvent", JsonObject().apply {
                addProperty("type", "mouseWheel")
                addProperty("x", e.x)
                addProperty("y", e.y)
                addProperty("deltaX", e.dx)
                addProperty("deltaY", e.dy)
            })
            // 输入法选好的文字整段输入
            "text" -> if (e.text.isNotEmpty()) cmdAsync("Input.insertText", JsonObject().apply { addProperty("text", e.text.take(2000)) })
            // 回车、退格、方向键等
            "key" -> {
                for (type in listOf("rawKeyDown", "keyUp")) {
                    cmdAsync("Input.dispatchKeyEvent", JsonObject().apply {
                        addProperty("type", type)
                        addProperty("key", e.key)
                        addProperty("code", e.code)
                        addProperty("windowsVirtualKeyCode", e.keyCode)
                        addProperty("nativeVirtualKeyCode", e.keyCode)
                    })
                    if (type == "rawKeyDown" && e.key == "Enter") {
                        cmdAsync("Input.dispatchKeyEvent", JsonObject().apply { addProperty("type", "char"); addProperty("text", "\r") })
                    }
                }
            }
            "back" -> cmdAsync("Runtime.evaluate", JsonObject().apply { addProperty("expression", "history.back()") })
            "forward" -> cmdAsync("Runtime.evaluate", JsonObject().apply { addProperty("expression", "history.forward()") })
            "reload" -> cmdAsync("Page.reload")
            // 手动切换手机版 / 电脑版（之后不再自动切换）
            "viewMode" -> {
                modeLocked = true
                setDesktop(e.action == "desktop")
            }
            "resize" -> if (e.width > 0 && e.height > 0) {
                val v = e.width.coerceIn(280, 1600) to e.height.coerceIn(280, 1600)
                if (v != viewport) {
                    viewport = v
                    if (!usingCloak || !desktop) applyViewport()
                    // 画面尺寸跟着视口变
                    startScreencast()
                }
            }
        }
    }

    /** 完成：当前网址、网页源码、网页里的 Cookie（按网站整理成 a=1; b=2）及浏览器 User-Agent */
    data class Result(val url: String, val html: String, val cookies: Map<String, String>, val userAgent: String? = null)

    suspend fun result(): Result {
        val url = evaluate("location.href") ?: currentUrl
        val html = evaluate("'<!DOCTYPE html>' + document.documentElement.outerHTML").orEmpty()
        return Result(url, html, cookies(url), userAgent())
    }

    /** 当前浏览器的真实 User-Agent（验证通过后需与 cf_clearance 配对供后续书源 HTTP 请求使用） */
    suspend fun userAgent(): String? =
        runCatching { evaluate("navigator.userAgent") }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 当前网页和打开的网页上的 Cookie（含 HttpOnly），按网站整理成 a=1; b=2 */
    suspend fun cookies(url: String = currentUrl): Map<String, String> {
        val urls = JsonArray().apply { listOf(url, req.url).distinct().forEach { add(it.substringBefore(",{")) } }
        val cookies = runCatching { cmd("Network.getCookies", JsonObject().apply { add("urls", urls) }) }.getOrNull()
            ?.getAsJsonArray("cookies")
        val byHost = LinkedHashMap<String, MutableList<String>>()
        cookies?.forEach { c ->
            val o = c.asJsonObject
            val domain = o.get("domain").asString.trimStart('.')
            val secure = o.get("secure")?.asBoolean == true
            byHost.getOrPut("${if (secure) "https" else "http"}://$domain/") { mutableListOf() }
                .add("${o.get("name").asString}=${o.get("value").asString}")
        }
        return byHost.mapValues { it.value.joinToString("; ") }
    }

    private suspend fun evaluate(js: String): String? {
        val res = cmd("Runtime.evaluate", JsonObject().apply {
            addProperty("expression", js)
            addProperty("returnByValue", true)
        })
        val v = res.getAsJsonObject("result")?.get("value") ?: return null
        return if (v.isJsonPrimitive) v.asString else v.toString()
    }

    suspend fun close() {
        if (!closed.compareAndSet(false, true)) {
            closedSignal.await()
            return
        }
        conn.removeListener(sessionId, listener)
        // 必须等上下文销毁后再释放队列；先释放会让下一个网站与旧验证页同时占用浏览器。
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            scope.coroutineContext[Job]?.cancel()
            try {
                dispose()
            } finally {
                closedSignal.complete(Unit)
            }
        }
    }
}
