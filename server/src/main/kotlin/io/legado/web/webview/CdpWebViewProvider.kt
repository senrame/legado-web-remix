package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.http.CookieManager
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import io.legado.web.security.NetworkGuard
import io.legado.web.security.ProxyResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 通过 Chrome DevTools Protocol 驱动外部浏览器（“系统设置”中的浏览器调试地址），实现阅读的 webView 功能：
 * - 加载页面（或直接加载给定的 html）后执行 js 取值
 * - sourceRegex：嗅探页面发出的资源请求地址
 * - overrideUrlRegex：捕获页面跳转地址
 *
 * @param cdp 浏览器的调试地址（如 http://browser:9222；后台设置修改后立即生效，下次使用时重新连接）
 * @param contexts 记录创建的浏览器上下文，服务被强制结束后下次连接时清理
 */
class CdpWebViewProvider(
    private val cdp: () -> String?,
    private val contexts: BrowserContexts,
    private val browserConnection: BrowserConnection = BrowserConnection(cdp, contexts),
    private val usingCloak: Boolean = false,
) : WebViewProvider, AutoCloseable {

    internal data class TimingConfig(
        val defaultPageTimeoutMs: Long = 60_000L,
        val defaultLoadTimeoutMs: Long = 30_000L,
        val defaultSnifferTimeoutMs: Long = 30_000L,
        val baseDelayMs: Long = 100L,
        val defaultHtmlExtraDelayMs: Long = 900L,
        val evalRetryIntervalsMs: List<Long> = listOf(200L, 400L, 600L, 800L, 1000L),
        val maxEvalRetries: Int = 30,
    )

    internal var timing: TimingConfig = TimingConfig()

    private val pageLimit = Semaphore(4)

    override suspend fun load(request: WebViewProvider.Request): WebViewProvider.Result =
        withPage(request) { conn, session, target -> runPage(conn, session, request, target) }

    internal suspend fun fetch(request: WebViewProvider.FetchRequest): WebViewProvider.FetchResult =
        pageLimit.withPermit {
            val targetUrl = request.url.substringBefore(",{").trim().toHttpUrlOrNull()
                ?: throw io.legado.app.exception.NoStackTraceException("无效的请求地址")
            withContext(Dispatchers.IO) {
                request.proxyServer?.let(NetworkGuard::checkBrowserProxy)
                val scopedAdminProxy = request.proxyServer != null && request.proxySites != null &&
                    ProxyResolver.allowsInBrowser(request.proxySites, targetUrl.toString())
                if (scopedAdminProxy) {
                    if (!NetworkGuard.browserRequestAllowedViaScopedProxy(targetUrl.toString())) {
                        throw NetworkGuard.BlockedException(targetUrl.host)
                    }
                } else {
                    NetworkGuard.checkHost(targetUrl.host)
                }
            }
            withIsolatedPage(request.proxyServer, request.proxyUser, request.timeout ?: timing.defaultLoadTimeoutMs) { conn, session, target ->
                runBrowserFetch(conn, session, request, targetUrl, target)
            }
        }

    internal suspend fun <T> withPage(
        request: WebViewProvider.Request,
        run: suspend (CdpConnection, String, String) -> T,
    ): T = pageLimit.withPermit {
        withContext(Dispatchers.IO) { request.proxyServer?.let(NetworkGuard::checkBrowserProxy) }
        withIsolatedPage(request.proxyServer, request.proxyUser, request.timeout, run)
    }

    internal suspend fun <T> withRssPlaybackPage(run: suspend (CdpConnection, String, String) -> T): T =
        pageLimit.withPermit {
            // RSS playback fulfills intercepted requests while offline. The fixed proxy denies Chromium network access.
            withIsolatedPage("http://127.0.0.1:9", null, null, run)
        }

    private suspend fun <T> withIsolatedPage(
        proxyServer: String?,
        proxyUser: String?,
        timeoutMs: Long? = null,
        run: suspend (CdpConnection, String, String) -> T,
    ): T {
        val (conn, addr) = browserConnection.acquire()
        var contextId: String? = null
        return try {
            // 每次都在新的浏览器上下文（相当于无痕窗口）中打开，用完销毁：不留 Cookie、缓存等数据，书源之间互不影响
            if (proxyServer != null && !proxyServer.startsWith("http") && !proxyUser.isNullOrEmpty()) {
                // Chrome 不支持带账号密码的 SOCKS 代理，直接报错，避免悄悄绕过代理直连
                throw io.legado.app.exception.NoStackTraceException("浏览器不支持带账号密码的 SOCKS 代理，请改用 HTTP 代理")
            }
            contextId = contexts.create(addr, conn, JsonObject().apply {
                addProperty("disposeOnDetach", true)
                proxyServer?.let {
                    addProperty("proxyServer", it)
                    addProperty("proxyBypassList", "<-loopback>")
                }
            })
            val targetId = conn.send("Target.createTarget", JsonObject().apply {
                addProperty("url", "about:blank")
                addProperty("browserContextId", contextId)
            }).get("targetId").asString
            val sessionId = conn.send("Target.attachToTarget", JsonObject().apply {
                addProperty("targetId", targetId)
                addProperty("flatten", true)
            }).get("sessionId").asString
            val effectiveTimeoutMs = timeoutMs?.coerceAtLeast(1L) ?: timing.defaultPageTimeoutMs
            withTimeout(effectiveTimeoutMs) {
                val page = async { run(conn, sessionId, targetId) }
                try {
                    select {
                        conn.disconnected.onAwait { throw it }
                        page.onAwait { it }
                    }
                } finally { page.cancel() }
            }
        } finally {
            try {
                contextId?.let { contexts.dispose(addr, conn, it) }
            } finally {
                browserConnection.release()
            }
        }
    }

    private suspend fun runPage(
        conn: CdpConnection,
        session: String,
        req: WebViewProvider.Request,
        mainFrame: String,
    ): WebViewProvider.Result {
        suspend fun cmd(method: String, params: JsonObject = JsonObject()) = conn.send(method, params, session)

        cmd("Page.enable")
        cmd("Network.enable")
        val pageUrl = req.url?.substringBefore(",{")?.trim() ?: "about:blank"
        val isHttpPage = pageUrl.startsWith("http://", ignoreCase = true) ||
            pageUrl.startsWith("https://", ignoreCase = true)
        val navUrl = if (isHttpPage) pageUrl else "http://localhost/"
        val rawHeaders = req.headerMap.orEmpty()
        // Referer 仅用于首次导航（与 Android WebView.loadUrl 及远程浏览器一致），避免覆盖第三方子资源/验证框请求头
        val referer = rawHeaders.entries
            .firstOrNull { it.key.trim().equals("Referer", ignoreCase = true) }
            ?.value?.trim()
            ?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        // 仅在普通无头浏览器（非 Cloak、非质询模式、非已通过质询的站点）且书源显式指定自定义 User-Agent 时覆盖 UA
        val customUa = extractCustomUserAgent(rawHeaders)
        val applyCustomUa = customUa != null && !usingCloak && !req.challenge &&
            (!isHttpPage || ChallengeSolver.userAgentFor(pageUrl) == null)
        if (applyCustomUa) {
            try {
                cmd("Network.setUserAgentOverride", JsonObject().apply {
                    addProperty("userAgent", customUa)
                })
            } catch (_: CdpCommandException) {
            }
        }
        val headers = filterExtraHeaders(rawHeaders, cloakPage = usingCloak)
        if (headers.isNotEmpty()) {
            cmd("Network.setExtraHTTPHeaders", JsonObject().apply {
                add("headers", JsonObject().apply { headers.forEach { (k, v) -> addProperty(k, v) } })
            })
        }
        val cookie = req.cookie?.takeIf { it.isNotBlank() }
            ?: rawHeaders.entries.firstOrNull { it.key.trim().equals("Cookie", ignoreCase = true) }?.value
        if (!cookie.isNullOrBlank() && isHttpPage) {
            val cookies = JsonArray()
            cookie.split(';').mapNotNull { c ->
                val kv = c.split('=', limit = 2)
                if (kv.size == 2 && kv[0].isNotBlank()) kv[0].trim() to kv[1].trim() else null
            }.forEach { (k, v) ->
                cookies.add(JsonObject().apply {
                    addProperty("name", k)
                    addProperty("value", v)
                    addProperty("url", pageUrl)
                })
            }
            if (cookies.size() > 0) {
                try {
                    cmd("Network.setCookies", JsonObject().apply { add("cookies", cookies) })
                } catch (_: CdpCommandException) {
                    // 个别书源可能包含非法 Cookie 字符；逐条降级注入，避免整页加载失败
                    for (entry in cookies) {
                        val single = JsonArray().apply { add(entry) }
                        try {
                            cmd("Network.setCookies", JsonObject().apply { add("cookies", single) })
                        } catch (_: CdpCommandException) {
                        }
                    }
                }
            }
        }

        val pageLoaded = Channel<Unit>(Channel.CONFLATED)
        val captured = CompletableDeferred<String>()
        val denied = CompletableDeferred<BrowserChallengeException>()
        val cloakChallengePending = AtomicBoolean(false)
        val cloakChallengeSeen = AtomicBoolean(false)
        val sourceRegex = req.sourceRegex?.takeIf { it.isNotBlank() }?.toRegex()
        val overrideRegex = req.overrideUrlRegex?.takeIf { it.isNotBlank() }?.toRegex()
        val html = req.html?.takeIf { it.isNotEmpty() }
        val htmlServed = AtomicBoolean(false)
        val initialDocSeen = AtomicBoolean(false)
        val currentMainUrl = AtomicReference(navUrl)
        // DNS checks and rule-mode bridge calls belong to the page lifetime and run away from the CDP reader thread.
        val guardJob = SupervisorJob(currentCoroutineContext()[Job])
        val guardScope = CoroutineScope(guardJob + Dispatchers.IO)
        val ruleBridge = req.ruleBridge?.takeIf { req.isRule && html != null }
        val bridgeBinding = if (ruleBridge != null) "__legadoBridge_${randomHex(12)}" else null
        val bridgeSecret = if (ruleBridge != null) randomHex(24) else null
        val bridgeCalls = AtomicInteger(0)
        val pendingBridgeWrites = ConcurrentHashMap.newKeySet<Job>()

        val listener: (String, JsonObject) -> Unit = listener@{ method, params ->
            when (method) {
                "Page.loadEventFired" -> pageLoaded.trySend(Unit)
                "Runtime.bindingCalled" -> {
                    val bridge = ruleBridge ?: return@listener
                    val expectedName = bridgeBinding ?: return@listener
                    val expectedSecret = bridgeSecret ?: return@listener
                    if (params.get("name")?.asString != expectedName) return@listener
                    val rawPayload = params.get("payload")?.asString ?: return@listener
                    if (rawPayload.length > MAX_BRIDGE_PAYLOAD_CHARS) return@listener
                    val job = guardScope.launch {
                        handleRuleBridgeCall(
                            conn = conn,
                            session = session,
                            bridge = bridge,
                            expectedSecret = expectedSecret,
                            navUrl = navUrl,
                            currentMainUrl = currentMainUrl,
                            bridgeCalls = bridgeCalls,
                            rawPayload = rawPayload,
                        )
                    }
                    pendingBridgeWrites.add(job)
                    job.invokeOnCompletion { pendingBridgeWrites.remove(job) }
                }
                "Page.frameNavigated" -> {
                    val frame = params.getAsJsonObject("frame")
                    if (frame != null && (!frame.has("parentId") || frame.get("id")?.asString == mainFrame)) {
                        frame.get("url")?.asString?.takeIf { it.isNotBlank() }?.let(currentMainUrl::set)
                    }
                }
                "Network.responseReceived" -> {
                    if (params.get("type")?.asString == "Document" && params.get("frameId")?.asString == mainFrame) {
                        val response = params.getAsJsonObject("response")
                        val status = response?.get("status")?.asInt ?: 0
                        val responseUrl = response?.get("url")?.asString.orEmpty()
                        val cfChallenge = hasChallengeHeader(response?.getAsJsonObject("headers"))
                        if (usingCloak && cfChallenge) {
                            // Cloak 遇到 Cloudflare 质询头（403/503/429 + cf-mitigated: challenge）时允许页面先完成质询跳转，不立即中止
                            cloakChallengeSeen.set(true)
                            cloakChallengePending.set(true)
                        } else if (cloakSwitchStatus(status) || cfChallenge) {
                            cloakChallengePending.set(false)
                            denied.complete(BrowserChallengeException(status, responseUrl, usingCloak))
                        } else if (status in 200..399) {
                            // 质询通过并加载到正常页面后清除质询态，避免多余等待并恢复嗅探捕获/脚本执行
                            cloakChallengePending.set(false)
                        }
                    }
                }
                "Fetch.authRequired" -> {
                    val isProxy = params.getAsJsonObject("authChallenge")?.get("source")?.asString == "Proxy"
                    conn.sendAsync("Fetch.continueWithAuth", JsonObject().apply {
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
                    }, session)
                }
                "Network.requestWillBeSent" -> {
                    val url = params.getAsJsonObject("request")?.get("url")?.asString
                    val type = params.get("type")?.asString
                    val frameId = params.get("frameId")?.asString
                    if (url != null && !cloakChallengePending.get()) {
                        if (sourceRegex != null && sourceRegex.matches(url)) captured.complete(url)
                        if (overrideRegex != null && type == "Document") {
                            val isInitialMainDoc = (frameId == null || frameId == mainFrame) &&
                                params.get("redirectResponse") == null &&
                                sameDocumentUrl(url, navUrl) &&
                                initialDocSeen.compareAndSet(false, true)
                            if (!isInitialMainDoc && overrideRegex.matches(url)) {
                                captured.complete(url)
                            }
                        }
                    }
                }
                "Page.frameRequestedNavigation" -> {
                    val url = params.get("url")?.asString
                    if (url != null && !cloakChallengePending.get() && overrideRegex != null && overrideRegex.matches(url)) {
                        captured.complete(url)
                    }
                }
                "Fetch.requestPaused" -> {
                    val requestId = params.get("requestId").asString
                    val reqUrl = params.getAsJsonObject("request")?.get("url")?.asString.orEmpty()
                    val frameId = params.get("frameId")?.asString
                    val isMainFrameDoc = params.get("resourceType")?.asString == "Document" &&
                        (frameId == null || frameId == mainFrame)
                    val isInitialHtml = html != null && isMainFrameDoc &&
                        sameDocumentUrl(reqUrl, navUrl) && htmlServed.compareAndSet(false, true)
                    if (!isInitialHtml) {
                        // 内网防护：页面里的请求（包括跳转、图片、脚本、接口）目标是本机或内网地址时让它失败
                        val scopedAdminProxy = req.proxyServer != null && req.proxySites != null
                        guardScope.launch {
                            val proxyAllowed = ProxyResolver.allowsInBrowser(req.proxySites, reqUrl)
                            val netAllowed = if (!proxyAllowed) false
                            else if (scopedAdminProxy) NetworkGuard.browserRequestAllowedViaScopedProxy(reqUrl)
                            else NetworkGuard.browserRequestAllowed(reqUrl)
                            if (!netAllowed) {
                                conn.sendAsync("Fetch.failRequest", JsonObject().apply {
                                    addProperty("requestId", requestId)
                                    addProperty("errorReason", "AccessDenied")
                                }, session)
                            } else {
                                conn.sendAsync("Fetch.continueRequest", JsonObject().apply { addProperty("requestId", requestId) }, session)
                            }
                        }
                        return@listener
                    }
                    // 用给定的 html 响应页面请求
                    conn.sendAsync("Fetch.fulfillRequest", JsonObject().apply {
                        addProperty("requestId", requestId)
                        addProperty("responseCode", 200)
                        add("responseHeaders", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("name", "Content-Type")
                                addProperty("value", "text/html; charset=utf-8")
                            })
                        })
                        addProperty("body", Base64.getEncoder().encodeToString(html.toByteArray()))
                    }, session)
                }
            }
        }
        try {
            conn.addListener(session, listener)
            if (ruleBridge != null && bridgeBinding != null && bridgeSecret != null) {
                try {
                    cmd("Runtime.enable")
                    cmd("Runtime.addBinding", JsonObject().apply { addProperty("name", bridgeBinding) })
                    val snapshot = ruleBridge.sourceSnapshot()
                    val bridgeScript = buildRuleBridgeScript(
                        bindingName = bridgeBinding,
                        secret = bridgeSecret,
                        expectedOrigin = urlOrigin(navUrl),
                        snapshot = snapshot,
                        ruleResult = req.ruleResult,
                    )
                    cmd("Page.addScriptToEvaluateOnNewDocument", JsonObject().apply {
                        addProperty("source", bridgeScript)
                    })
                } catch (_: CdpCommandException) {
                    // Mock or restricted CDP endpoint without binding support degrades gracefully.
                }
            }
            val proxyAuth = !req.proxyUser.isNullOrEmpty()
            if (NetworkGuard.isEnabled || proxyAuth || req.proxySites != null) {
                // 内网防护：拦截页面的所有请求逐个检查（给定 html 时页面请求仍由下面的 fulfillRequest 响应）
                cmd("Fetch.enable", JsonObject().apply {
                    add("patterns", JsonArray().apply { add(JsonObject().apply { addProperty("urlPattern", "*") }) })
                    if (proxyAuth) addProperty("handleAuthRequests", true)
                })
            } else if (html != null) {
                cmd("Fetch.enable", JsonObject().apply {
                    add("patterns", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("urlPattern", "*")
                            addProperty("resourceType", "Document")
                        })
                    })
                })
            }
            cmd("Page.navigate", JsonObject().apply {
                addProperty("url", navUrl)
                referer?.let { addProperty("referrer", it) }
            })

            if (req.challenge) {
                // Cloak 自动解 Cloudflare/WAF 质询时，初始质询页本身返回 HTTP 403，不能在收到 403 时立刻中断 awaitChallenge
                if (usingCloak) return awaitChallenge(conn, session, navUrl)
                return coroutineScope {
                    val checking = async { awaitChallenge(conn, session, navUrl) }
                    try {
                        select {
                            denied.onAwait { throw it }
                            checking.onAwait { it }
                        }
                    } finally { checking.cancel() }
                }
            }
            if (sourceRegex != null || overrideRegex != null) {
                val url = awaitSniffer(conn, session, req, pageLoaded, captured, denied, cloakChallengePending)
                if (usingCloak && cloakChallengeSeen.get() && io.legado.app.help.engine.EngineContext.currentUserId > 0L) {
                    runCatching { evaluate(conn, session, "navigator.userAgent") }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { ua -> ChallengeSolver.saveUserAgent(currentMainUrl.get(), ua) }
                }
                val responseCookies = collectScopedCookies(
                    conn = conn,
                    session = session,
                    candidateUrls = listOf(navUrl, currentMainUrl.get(), url),
                    isSyntheticLocalhost = !isHttpPage,
                )
                val resultUrl = if (url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)) url else navUrl
                return WebViewProvider.Result(resultUrl, url, responseCookies = responseCookies)
            }
            withTimeoutOrNull(timing.defaultLoadTimeoutMs) {
                select {
                    denied.onAwait { throw it }
                    pageLoaded.onReceive { }
                }
            }
            if (denied.isCompleted) throw denied.await()
            if (usingCloak && cloakChallengePending.compareAndSet(true, false)) {
                val solved = awaitChallenge(conn, session, navUrl)
                if (io.legado.app.help.engine.EngineContext.currentUserId > 0L) {
                    solved.userAgent?.takeIf { it.isNotBlank() }?.let { ua ->
                        ChallengeSolver.saveUserAgent(solved.url, ua)
                    }
                }
                while (pageLoaded.tryReceive().isSuccess) {
                    // 清空质询跳转期间积压的 load 事件，随后在真正页面上继续执行规则脚本
                }
            } else if (usingCloak && cloakChallengeSeen.get() && io.legado.app.help.engine.EngineContext.currentUserId > 0L) {
                runCatching { evaluate(conn, session, "navigator.userAgent") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { ua -> ChallengeSolver.saveUserAgent(currentMainUrl.get(), ua) }
            }
            val ruleResultValue = req.ruleResult?.takeIf { req.isRule && html != null }
            suspend fun injectRuleResult() {
                val raw = ruleResultValue ?: return
                try {
                    evaluateSideEffect(conn, session, "window.result = ${jsStringLiteral(raw)}; void 0;")
                } catch (_: CdpCommandException) {
                    // Page navigation in flight; subsequent load event will re-inject.
                }
            }
            injectRuleResult()
            val customJs = req.javaScript?.takeIf { it.isNotBlank() }
            val requestedDelay = req.delayTime.coerceAtLeast(0L)
            val effectiveDelay = if (customJs == null && requestedDelay == 0L) {
                timing.defaultHtmlExtraDelayMs
            } else {
                requestedDelay
            }
            val initialDelayMs = timing.baseDelayMs + effectiveDelay
            awaitDelayOrDenied(initialDelayMs, denied)
            // 若在等待期间发生重定向并重新完成加载，与原版 onPageFinished 一致重注结果并再等待一次
            if (pageLoaded.tryReceive().isSuccess) {
                injectRuleResult()
                awaitDelayOrDenied(initialDelayMs, denied)
            }
            val js = customJs ?: DEFAULT_HTML_JS
            val intervals = timing.evalRetryIntervalsMs
            var result: String? = null
            var retry = 0
            while (true) {
                if (denied.isCompleted) throw denied.await()
                if (pageLoaded.tryReceive().isSuccess) injectRuleResult()
                val value = try {
                    evaluate(conn, session, js)
                } catch (_: CdpCommandException) {
                    null
                }
                if (!value.isNullOrEmpty()) {
                    result = value
                    break
                }
                if (retry >= timing.maxEvalRetries) {
                    throw io.legado.app.exception.NoStackTraceException("js执行超时")
                }
                val nextDelay = intervals.getOrElse(retry) { intervals.lastOrNull() ?: 1000L }
                retry++
                awaitDelayOrDenied(nextDelay, denied)
            }
            val finalUrl = try {
                evaluate(conn, session, "location.href") ?: navUrl
            } catch (_: CdpCommandException) {
                navUrl
            }
            // 等待本次页面内触发的变量/缓存写入完成，避免返回前丢写
            if (pendingBridgeWrites.isNotEmpty()) {
                withTimeoutOrNull(2_000L) {
                    pendingBridgeWrites.toList().forEach { runCatching { it.join() } }
                }
            }
            val responseCookies = collectScopedCookies(
                conn = conn,
                session = session,
                candidateUrls = listOf(navUrl, finalUrl),
                isSyntheticLocalhost = !isHttpPage,
            )
            return WebViewProvider.Result(finalUrl, result, responseCookies = responseCookies)
        } finally {
            conn.removeListener(session, listener)
            pageLoaded.close()
            guardJob.cancel()
        }
    }

    private suspend fun runBrowserFetch(
        conn: CdpConnection,
        session: String,
        req: WebViewProvider.FetchRequest,
        targetUrl: HttpUrl,
        mainFrame: String,
    ): WebViewProvider.FetchResult {
        suspend fun cmd(method: String, params: JsonObject = JsonObject()) = conn.send(method, params, session)
        cmd("Page.enable")
        cmd("Network.enable")
        val origin = "${targetUrl.scheme}://${targetUrl.host}" +
            if ((targetUrl.scheme == "http" && targetUrl.port == 80) ||
                (targetUrl.scheme == "https" && targetUrl.port == 443)
            ) "" else ":${targetUrl.port}"
        val bridgeUrl = "$origin/__legado_fetch_bridge__"
        val extraHeaders = filterExtraHeaders(req.headerMap)
            .filterKeys { !it.trim().equals("Content-Type", ignoreCase = true) }
        if (extraHeaders.isNotEmpty()) {
            cmd("Network.setExtraHTTPHeaders", JsonObject().apply {
                add("headers", JsonObject().apply { extraHeaders.forEach { (k, v) -> addProperty(k, v) } })
            })
        }
        val cookie = req.cookie?.takeIf { it.isNotBlank() }
            ?: req.headerMap.entries.firstOrNull { it.key.trim().equals("Cookie", ignoreCase = true) }?.value
        if (!cookie.isNullOrBlank()) {
            val cookies = JsonArray()
            cookie.split(';').mapNotNull { c ->
                val kv = c.split('=', limit = 2)
                if (kv.size == 2 && kv[0].isNotBlank()) kv[0].trim() to kv[1].trim() else null
            }.forEach { (k, v) ->
                cookies.add(JsonObject().apply {
                    addProperty("name", k)
                    addProperty("value", v)
                    addProperty("url", targetUrl.toString())
                })
            }
            if (cookies.size() > 0) {
                try {
                    cmd("Network.setCookies", JsonObject().apply { add("cookies", cookies) })
                } catch (_: CdpCommandException) {
                    for (entry in cookies) {
                        val single = JsonArray().apply { add(entry) }
                        try {
                            cmd("Network.setCookies", JsonObject().apply { add("cookies", single) })
                        } catch (_: CdpCommandException) {
                        }
                    }
                }
            }
        }
        val pageLoaded = Channel<Unit>(Channel.CONFLATED)
        val bridgeServed = AtomicBoolean(false)
        val guardJob = SupervisorJob(currentCoroutineContext()[Job])
        val guardScope = CoroutineScope(guardJob + Dispatchers.IO)
        val listener: (String, JsonObject) -> Unit = listener@{ method, params ->
            when (method) {
                "Page.loadEventFired" -> pageLoaded.trySend(Unit)
                "Fetch.authRequired" -> {
                    val isProxy = params.getAsJsonObject("authChallenge")?.get("source")?.asString == "Proxy"
                    conn.sendAsync("Fetch.continueWithAuth", JsonObject().apply {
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
                    }, session)
                }
                "Fetch.requestPaused" -> {
                    val requestId = params.get("requestId").asString
                    val reqUrl = params.getAsJsonObject("request")?.get("url")?.asString.orEmpty()
                    val frameId = params.get("frameId")?.asString
                    val isBridgeDoc = params.get("resourceType")?.asString == "Document" &&
                        (frameId == null || frameId == mainFrame) &&
                        sameDocumentUrl(reqUrl, bridgeUrl) &&
                        bridgeServed.compareAndSet(false, true)
                    if (isBridgeDoc) {
                        conn.sendAsync("Fetch.fulfillRequest", JsonObject().apply {
                            addProperty("requestId", requestId)
                            addProperty("responseCode", 200)
                            add("responseHeaders", JsonArray().apply {
                                add(JsonObject().apply {
                                    addProperty("name", "Content-Type")
                                    addProperty("value", "text/html; charset=utf-8")
                                })
                            })
                            addProperty("body", Base64.getEncoder().encodeToString("<!doctype html>".toByteArray()))
                        }, session)
                        return@listener
                    }
                    val scopedAdminProxy = req.proxyServer != null && req.proxySites != null
                    guardScope.launch {
                        val proxyAllowed = ProxyResolver.allowsInBrowser(req.proxySites, reqUrl)
                        val netAllowed = if (!proxyAllowed) false
                        else if (scopedAdminProxy) NetworkGuard.browserRequestAllowedViaScopedProxy(reqUrl)
                        else NetworkGuard.browserRequestAllowed(reqUrl)
                        if (!netAllowed) {
                            conn.sendAsync("Fetch.failRequest", JsonObject().apply {
                                addProperty("requestId", requestId)
                                addProperty("errorReason", "AccessDenied")
                            }, session)
                        } else {
                            conn.sendAsync("Fetch.continueRequest", JsonObject().apply { addProperty("requestId", requestId) }, session)
                        }
                    }
                }
            }
        }
        try {
            conn.addListener(session, listener)
            val proxyAuth = !req.proxyUser.isNullOrEmpty()
            cmd("Fetch.enable", JsonObject().apply {
                add("patterns", JsonArray().apply { add(JsonObject().apply { addProperty("urlPattern", "*") }) })
                if (proxyAuth) addProperty("handleAuthRequests", true)
            })
            cmd("Page.navigate", JsonObject().apply { addProperty("url", bridgeUrl) })
            withTimeoutOrNull(5_000L) { pageLoaded.receive() }
                ?: throw io.legado.app.exception.NoStackTraceException("Cloak 请求初始化超时")

            val referer = req.headerMap.entries
                .firstOrNull { it.key.trim().equals("Referer", ignoreCase = true) }
                ?.value?.trim()
                ?.takeIf { sameOrigin(it, origin) }
            val bodyBase64 = req.body?.let { Base64.getEncoder().encodeToString(it) }
            val fetchExpr = buildBrowserFetchScript(
                url = targetUrl.toString(),
                method = req.method,
                contentType = req.contentType,
                bodyBase64 = bodyBase64,
                referer = referer,
                maxBytes = MAX_CLOAK_FETCH_BYTES,
            )
            val rawJson = evaluate(conn, session, fetchExpr)
                ?: throw io.legado.app.exception.NoStackTraceException("Cloak 请求无返回")
            val parsed = runCatching { JsonParser.parseString(rawJson).asJsonObject }.getOrNull()
                ?: throw io.legado.app.exception.NoStackTraceException("Cloak 请求结果无效")
            parsed.get("error")?.takeIf { !it.isJsonNull }?.asString?.let { err ->
                throw io.legado.app.exception.NoStackTraceException("Cloak 请求失败: $err")
            }
            val status = parsed.get("status")?.asInt ?: 0
            val finalUrl = parsed.get("url")?.asString?.takeIf { it.isNotBlank() } ?: targetUrl.toString()
            val contentType = parsed.get("contentType")?.takeIf { !it.isJsonNull }?.asString
            val bodyBytes = parsed.get("bodyBase64")?.asString?.let {
                if (it.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(it)
            } ?: ByteArray(0)
            val responseCookies = collectScopedCookies(
                conn = conn,
                session = session,
                candidateUrls = listOf(targetUrl.toString(), finalUrl),
                isSyntheticLocalhost = false,
            )
            return WebViewProvider.FetchResult(
                status = status,
                url = finalUrl,
                body = bodyBytes,
                contentType = contentType,
                responseCookies = responseCookies,
            )
        } finally {
            conn.removeListener(session, listener)
            pageLoaded.close()
            guardJob.cancel()
        }
    }

    private suspend fun handleRuleBridgeCall(
        conn: CdpConnection,
        session: String,
        bridge: WebViewProvider.RuleBridge,
        expectedSecret: String,
        navUrl: String,
        currentMainUrl: AtomicReference<String>,
        bridgeCalls: AtomicInteger,
        rawPayload: String,
    ) {
        val msg = runCatching { JsonParser.parseString(rawPayload).asJsonObject }.getOrNull() ?: return
        if (msg.get("secret")?.asString != expectedSecret) return
        if (!sameOrigin(currentMainUrl.get(), navUrl)) return
        val op = msg.get("op")?.asString ?: return
        val id = msg.get("id")?.takeIf { !it.isJsonNull }?.asString
        if (bridgeCalls.incrementAndGet() > MAX_BRIDGE_CALLS) {
            if (id != null && BRIDGE_ID_REGEX.matches(id)) {
                deliverBridgeResult(conn, session, id, false, "桥接调用次数超过上限")
            }
            return
        }
        when (op) {
            "source.put" -> {
                val k = msg.get("key")?.asString ?: return
                val v = msg.get("value")?.takeIf { !it.isJsonNull }?.asString
                runCatching { bridge.putSourceVariable(k, v) }
            }
            "source.setVariable" -> {
                val v = msg.get("value")?.takeIf { !it.isJsonNull }?.asString
                runCatching { bridge.setSourceVariable(v) }
            }
            "cache.put" -> {
                val k = msg.get("key")?.asString ?: return
                val v = msg.get("value")?.asString.orEmpty()
                val ttl = msg.get("saveTime")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 0
                runCatching { bridge.cachePut(k, v, ttl) }
            }
            "cache.putMemory" -> {
                val k = msg.get("key")?.asString ?: return
                val v = msg.get("value")?.asString.orEmpty()
                runCatching { bridge.cachePutMemory(k, v) }
            }
            "cache.delete" -> {
                val k = msg.get("key")?.asString ?: return
                runCatching { bridge.cacheDelete(k) }
            }
            "cache.deleteMemory" -> {
                val k = msg.get("key")?.asString ?: return
                runCatching { bridge.cacheDeleteMemory(k) }
            }
            "java.toast" -> runCatching { bridge.toast(msg.get("msg")?.takeIf { !it.isJsonNull }?.asString) }
            "java.log" -> runCatching { bridge.log(msg.get("msg")?.takeIf { !it.isJsonNull }?.asString) }
            "java.request" -> {
                if (id == null || !BRIDGE_ID_REGEX.matches(id)) return
                val funName = msg.get("funName")?.asString ?: return
                val params = msg.getAsJsonArray("params")?.map { el ->
                    if (el == null || el.isJsonNull) null else if (el.isJsonPrimitive) el.asString else el.toString()
                }.orEmpty()
                val outcome = runCatching { bridge.request(funName, params) }
                outcome.fold(
                    onSuccess = { deliverBridgeResult(conn, session, id, true, it.take(MAX_BRIDGE_PAYLOAD_CHARS)) },
                    onFailure = { deliverBridgeResult(conn, session, id, false, (it.message ?: it.javaClass.simpleName).take(1024)) },
                )
            }
        }
    }

    private suspend fun deliverBridgeResult(
        conn: CdpConnection,
        session: String,
        id: String,
        ok: Boolean,
        value: String,
    ) {
        val expr = "window.__legadoBridgeResolve && window.__legadoBridgeResolve(${jsStringLiteral(id)}, $ok, ${jsStringLiteral(value)}); void 0;"
        runCatching { evaluateSideEffect(conn, session, expr) }
    }

    private suspend fun awaitSniffer(
        conn: CdpConnection,
        session: String,
        req: WebViewProvider.Request,
        pageLoaded: Channel<Unit>,
        captured: CompletableDeferred<String>,
        denied: CompletableDeferred<BrowserChallengeException>,
        cloakChallengePending: AtomicBoolean = AtomicBoolean(false),
    ): String {
        val snifferJs = req.javaScript?.takeIf { it.isNotBlank() }
        val requestedDelay = req.delayTime.coerceAtLeast(0L)
        val jsDelayMs = timing.baseDelayMs + requestedDelay
        suspend fun race(): String = coroutineScope {
            val jsRunner = snifferJs?.let { script ->
                launch {
                    var scheduled: Job? = null
                    for (ignored in pageLoaded) {
                        scheduled?.cancel()
                        if (cloakChallengePending.get()) continue
                        scheduled = launch {
                            delay(jsDelayMs)
                            if (captured.isCompleted || denied.isCompleted || cloakChallengePending.get()) return@launch
                            try {
                                evaluateSideEffect(conn, session, script)
                            } catch (_: CdpCommandException) {
                                // Script-triggered navigation/reload can invalidate the current execution context.
                            }
                        }
                    }
                }
            }
            try {
                select {
                    denied.onAwait { throw it }
                    captured.onAwait { it }
                }
            } finally {
                jsRunner?.cancel()
            }
        }
        if (req.timeout != null) return race()
        val snifferTimeoutMs = if (requestedDelay > 0L) {
            maxOf(
                timing.defaultSnifferTimeoutMs,
                (jsDelayMs + 5_000L).coerceAtMost(timing.defaultPageTimeoutMs),
            )
        } else {
            timing.defaultSnifferTimeoutMs
        }
        return withTimeoutOrNull(snifferTimeoutMs) { race() }
            ?: throw io.legado.app.exception.NoStackTraceException("webView 未嗅探到匹配的地址")
    }

    private suspend fun awaitDelayOrDenied(
        delayMs: Long,
        denied: CompletableDeferred<BrowserChallengeException>,
    ) {
        if (denied.isCompleted) throw denied.await()
        if (delayMs <= 0L) return
        withTimeoutOrNull(delayMs) {
            throw denied.await()
        }
    }

    private fun sameDocumentUrl(actual: String, expected: String): Boolean {
        val a = actual.substringBefore('#')
        val b = expected.substringBefore('#')
        if (a == b) return true
        val parsedA = a.toHttpUrlOrNull() ?: return false
        val parsedB = b.toHttpUrlOrNull() ?: return false
        return parsedA == parsedB
    }

    private suspend fun evaluateSideEffect(conn: CdpConnection, session: String, js: String) {
        conn.send("Runtime.evaluate", JsonObject().apply {
            addProperty("expression", js)
            addProperty("returnByValue", false)
            addProperty("awaitPromise", false)
        }, session)
    }

    private suspend fun collectScopedCookies(
        conn: CdpConnection,
        session: String,
        candidateUrls: List<String>,
        isSyntheticLocalhost: Boolean,
    ): List<WebViewProvider.ScopedCookies> {
        val targets = candidateUrls
            .mapNotNull { raw ->
                val cleaned = raw.substringBefore(",{").trim()
                val parsed = cleaned.toHttpUrlOrNull() ?: return@mapNotNull null
                if (isSyntheticLocalhost && parsed.host.equals("localhost", ignoreCase = true)) return@mapNotNull null
                parsed
            }
            .distinctBy { it.toString() }
        if (targets.isEmpty()) return emptyList()
        val urlsParam = JsonArray().apply { targets.forEach { add(it.toString()) } }
        val response = withTimeoutOrNull(2_000L) {
            runCatching {
                conn.send("Network.getCookies", JsonObject().apply { add("urls", urlsParam) }, session)
            }.getOrNull()
        } ?: return emptyList()
        val rawCookies = response.getAsJsonArray("cookies") ?: return emptyList()
        if (rawCookies.size() == 0) return emptyList()
        val parsedCookies = rawCookies.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseCdpCookie)
        }
        if (parsedCookies.isEmpty()) return emptyList()
        val byHost = LinkedHashMap<String, Pair<HttpUrl, LinkedHashMap<Pair<String, String>, Cookie>>>()
        for (target in targets) {
            val matching = parsedCookies.filter { it.matches(target) }
            if (matching.isEmpty()) continue
            val entry = byHost.getOrPut(target.host) { target to LinkedHashMap() }
            matching.forEach { c -> entry.second[c.name to c.path] = c }
        }
        return byHost.values.map { (url, map) -> WebViewProvider.ScopedCookies(url, map.values.toList()) }
    }

    /** 等待质询页自动跳转到真正的页面，最多 45 秒；取出页面的 Cookie 与浏览器 User-Agent */
    private suspend fun awaitChallenge(conn: CdpConnection, session: String, navUrl: String): WebViewProvider.Result {
        val stillChallenge = """(function(){var t=document.title||'';var h=document.documentElement?document.documentElement.innerHTML.slice(0,32768):'';
            |var txt=(document.body&&document.body.innerText?document.body.innerText:'').trim();
            |var jsCookieGate=txt.length<=240&&h.length<=16384&&/\.cookie\s*=/.test(h)&&/location\s*(?:\.\s*(?:reload|replace|assign)\s*\(|\.\s*href\s*=|\s*=)/.test(h);
            |return document.readyState!=='complete'||jsCookieGate||/Just a moment|Checking your browser|请稍候|请稍后/i.test(t)||h.indexOf('/cdn-cgi/challenge-platform/')>=0||h.indexOf('_cf_chl_opt')>=0})()""".trimMargin()
        delay(2000)
        var passed = false
        for (i in 0 until 45) {
            if (evaluate(conn, session, stillChallenge) == "false") {
                passed = true
                break
            }
            delay(1000)
        }
        if (!passed) throw io.legado.app.exception.NoStackTraceException("网站验证未在 45 秒内通过（可能需要人工点击验证）")
        val finalUrl = evaluate(conn, session, "location.href") ?: navUrl
        val ua = evaluate(conn, session, "navigator.userAgent")
        val urls = JsonArray().apply { listOf(navUrl, finalUrl).distinct().forEach { add(it) } }
        val cookies = conn.send("Network.getCookies", JsonObject().apply { add("urls", urls) }, session)
            .getAsJsonArray("cookies")
            ?.joinToString("; ") { c -> c.asJsonObject.let { "${it.get("name").asString}=${it.get("value").asString}" } }
        return WebViewProvider.Result(finalUrl, "", cookies, ua)
    }

    internal suspend fun evaluate(conn: CdpConnection, session: String, js: String): String? {
        val res = conn.send("Runtime.evaluate", JsonObject().apply {
            addProperty("expression", js)
            addProperty("returnByValue", true)
            addProperty("awaitPromise", true)
        }, session)
        if (res.has("exceptionDetails")) return null
        val r = res.getAsJsonObject("result") ?: return null
        val v = r.get("value") ?: return null
        if (v.isJsonNull) return null
        return if (v.isJsonPrimitive) v.asString else v.toString()
    }

    override fun close() {
        browserConnection.close()
    }

    companion object {
        private const val DEFAULT_HTML_JS = "document.documentElement.outerHTML"
        private const val MAX_COOKIE_EXPIRES_MS = 253402300799999L
        private const val MAX_BRIDGE_CALLS = 32
        private const val MAX_BRIDGE_PAYLOAD_CHARS = 2 * 1024 * 1024
        private const val MAX_CLOAK_FETCH_BYTES = 16 * 1024 * 1024
        private val BRIDGE_ID_REGEX = Regex("^[A-Za-z0-9_.:-]{1,128}$")
        private val secureRandom = SecureRandom()
        private val SKIPPED_EXTRA_HEADERS = setOf(
            "user-agent", "cookie", "referer", "host", "content-length",
            "accept-encoding", "connection", "keep-alive", "origin",
            "upgrade-insecure-requests",
            CookieManager.cookieJarHeader.lowercase(), "proxy",
        )
        private val CLOAK_PAGE_SKIPPED_HEADERS = setOf(
            "accept", "accept-language", "dnt", "x-requested-with",
        )

        private fun randomHex(bytes: Int): String {
            val buf = ByteArray(bytes)
            secureRandom.nextBytes(buf)
            return buf.joinToString("") { "%02x".format(it) }
        }

        internal fun urlOrigin(raw: String): String {
            val parsed = raw.substringBefore(",{").trim().toHttpUrlOrNull() ?: return ""
            val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
                (parsed.scheme == "https" && parsed.port == 443)
            return "${parsed.scheme.lowercase()}://${parsed.host.lowercase()}" +
                if (defaultPort) "" else ":${parsed.port}"
        }

        internal fun sameOrigin(a: String, b: String): Boolean {
            val oa = urlOrigin(a)
            val ob = urlOrigin(b)
            return oa.isNotEmpty() && oa == ob
        }

        internal fun buildRuleBridgeScript(
            bindingName: String,
            secret: String,
            expectedOrigin: String,
            snapshot: WebViewProvider.SourceSnapshot,
            ruleResult: String?,
        ): String {
            val varsJson = JsonObject().apply { snapshot.variables.forEach { (k, v) -> addProperty(k, v) } }.toString()
            val resultAssign = if (ruleResult != null) "window.result = ${jsStringLiteral(ruleResult)};" else ""
            return """
                (function() {
                  if (${jsStringLiteral(expectedOrigin)} && location.origin !== ${jsStringLiteral(expectedOrigin)}) return;
                  var send = window[${jsStringLiteral(bindingName)}];
                  if (typeof send !== 'function') return;
                  try { delete window[${jsStringLiteral(bindingName)}]; } catch (_) {}
                  var SECRET = ${jsStringLiteral(secret)};
                  var callbacks = Object.create(null);
                  var kv = $varsJson;
                  var rawVar = ${jsStringLiteral(snapshot.variable)};
                  var diskCache = Object.create(null);
                  var memCache = Object.create(null);
                  function emit(payload) {
                    payload.secret = SECRET;
                    try { send(JSON.stringify(payload)); } catch (_) {}
                  }
                  function makeId(name) {
                    return 'req_' + name + '_' + Date.now() + '_' + Math.random().toString(36).slice(2, 10);
                  }
                  function normParams(args) {
                    return Array.prototype.map.call(args, function(p) { return p == null ? null : String(p); });
                  }
                  window.__legadoBridgeResolve = function(id, ok, val) {
                    var cb = callbacks[id];
                    if (!cb) return;
                    delete callbacks[id];
                    memCache[id] = val;
                    if (ok) cb.resolve(val);
                    else cb.reject(new Error(val || 'bridge error'));
                  };
                  var sourceObj = {
                    getKey: function() { return ${jsStringLiteral(snapshot.key)}; },
                    getTag: function() { return ${jsStringLiteral(snapshot.tag)}; },
                    getLoginHeader: function() { return ${jsStringLiteral(snapshot.loginHeader)}; },
                    getVariable: function() { return rawVar; },
                    setVariable: function(v) {
                      rawVar = v == null ? '' : String(v);
                      try {
                        var parsed = JSON.parse(rawVar);
                        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                          kv = Object.create(null);
                          Object.keys(parsed).forEach(function(k) {
                            if (parsed[k] != null) kv[k] = String(parsed[k]);
                          });
                        }
                      } catch (_) {}
                      emit({ op: 'source.setVariable', value: v == null ? null : String(v) });
                    },
                    putVariable: function(v) { this.setVariable(v); },
                    get: function(k) {
                      var key = String(k || '');
                      return Object.prototype.hasOwnProperty.call(kv, key) ? kv[key] : '';
                    },
                    put: function(k, v) {
                      var key = String(k || '');
                      var val = v == null ? '' : String(v);
                      kv[key] = val;
                      emit({ op: 'source.put', key: key, value: val });
                      return val;
                    }
                  };
                  var cacheObj = {
                    get: function(k) { var key = String(k || ''); return Object.prototype.hasOwnProperty.call(diskCache, key) ? diskCache[key] : null; },
                    getFromMemory: function(k) { var key = String(k || ''); return Object.prototype.hasOwnProperty.call(memCache, key) ? memCache[key] : null; },
                    put: function(k, v, ttl) {
                      var key = String(k || ''), val = v == null ? '' : String(v);
                      diskCache[key] = val;
                      emit({ op: 'cache.put', key: key, value: val, saveTime: Number(ttl) || 0 });
                    },
                    putMemory: function(k, v) {
                      var key = String(k || ''), val = v == null ? '' : String(v);
                      memCache[key] = val;
                      emit({ op: 'cache.putMemory', key: key, value: val });
                    },
                    delete: function(k) {
                      var key = String(k || '');
                      delete diskCache[key];
                      delete memCache[key];
                      emit({ op: 'cache.delete', key: key });
                    },
                    deleteMemory: function(k) {
                      var key = String(k || '');
                      delete memCache[key];
                      emit({ op: 'cache.deleteMemory', key: key });
                    }
                  };
                  function callRequest(funName, args) {
                    return new Promise(function(resolve, reject) {
                      var id = makeId(funName);
                      callbacks[id] = { resolve: resolve, reject: reject };
                      emit({ op: 'java.request', id: id, funName: String(funName), params: normParams(args) });
                    });
                  }
                  var javaObj = {
                    toast: function(msg) { emit({ op: 'java.toast', msg: msg == null ? null : String(msg) }); },
                    longToast: function(msg) { emit({ op: 'java.toast', msg: msg == null ? null : String(msg) }); },
                    log: function(msg) { var s = msg == null ? '' : String(msg); emit({ op: 'java.log', msg: s }); return s; },
                    request: function(funName, jsParam, id) {
                      var reqId = id ? String(id) : makeId(funName);
                      emit({ op: 'java.request', id: reqId, funName: String(funName), params: normParams(jsParam || []) });
                    }
                  };
                  window.source = sourceObj;
                  window.cache = cacheObj;
                  window.java = javaObj;
                  var helpers = [
                    'run', 'ajaxAwait', 'connectAwait', 'getAwait', 'headAwait', 'postAwait',
                    'webViewAwait', 'webViewGetSourceAwait', 'decryptStrAwait', 'encryptBase64Await',
                    'encryptHexAwait', 'createSignHexAwait', 'getStringAwait', 'getStringListAwait',
                    'sourceGet', 'cacheGet', 'cacheGetMemory'
                  ];
                  helpers.forEach(function(fn) {
                    window[fn] = function() { return callRequest(fn, arguments); };
                  });
                  $resultAssign
                })();
            """.trimIndent()
        }

        internal fun buildBrowserFetchScript(
            url: String,
            method: String,
            contentType: String?,
            bodyBase64: String?,
            referer: String?,
            maxBytes: Int,
        ): String {
            val initHeaders = JsonObject().apply {
                contentType?.takeIf { it.isNotBlank() }?.let { addProperty("Content-Type", it) }
            }
            return """
                (async function() {
                  try {
                    var init = {
                      method: ${jsStringLiteral(method)},
                      credentials: 'include',
                      redirect: 'follow',
                      headers: $initHeaders
                    };
                    ${if (referer != null) "init.referrer = ${jsStringLiteral(referer)};" else ""}
                    ${if (bodyBase64 != null) """
                    var bin = atob(${jsStringLiteral(bodyBase64)});
                    var u8 = new Uint8Array(bin.length);
                    for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
                    init.body = u8;
                    """.trimIndent() else ""}
                    var res = await fetch(${jsStringLiteral(url)}, init);
                    var cl = Number(res.headers.get('content-length') || '0');
                    if (cl > $maxBytes) return JSON.stringify({ error: 'response too large' });
                    var chunks = [];
                    var total = 0;
                    if (res.body && res.body.getReader) {
                      var reader = res.body.getReader();
                      while (true) {
                        var step = await reader.read();
                        if (step.done) break;
                        total += step.value.byteLength;
                        if (total > $maxBytes) {
                          try { await reader.cancel(); } catch (_) {}
                          return JSON.stringify({ error: 'response too large' });
                        }
                        chunks.push(step.value);
                      }
                    } else {
                      var ab = await res.arrayBuffer();
                      if (ab.byteLength > $maxBytes) return JSON.stringify({ error: 'response too large' });
                      chunks.push(new Uint8Array(ab));
                      total = ab.byteLength;
                    }
                    var merged = new Uint8Array(total);
                    var off = 0;
                    for (var c = 0; c < chunks.length; c++) {
                      merged.set(chunks[c], off);
                      off += chunks[c].byteLength;
                    }
                    var parts = [];
                    for (var p = 0; p < merged.length; p += 0x8000) {
                      parts.push(String.fromCharCode.apply(null, merged.subarray(p, Math.min(p + 0x8000, merged.length))));
                    }
                    return JSON.stringify({
                      status: res.status,
                      url: res.url || ${jsStringLiteral(url)},
                      contentType: res.headers.get('content-type') || '',
                      bodyBase64: btoa(parts.join(''))
                    });
                  } catch (e) {
                    return JSON.stringify({ error: String((e && e.message) || e || 'fetch error') });
                  }
                })()
            """.trimIndent()
        }

        internal fun extractCustomUserAgent(headerMap: Map<String, String>): String? {
            val exact = headerMap.entries.firstOrNull { it.key == "User-Agent" }?.value?.trim()
            val candidate = exact?.takeIf { it.isNotEmpty() }
                ?: headerMap.entries.firstOrNull { it.key.trim().equals("User-Agent", ignoreCase = true) }?.value?.trim()
            return candidate?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        }

        internal fun filterExtraHeaders(
            headerMap: Map<String, String>,
            cloakPage: Boolean = false,
        ): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            headerMap.forEach { (name, value) ->
                val normalized = name.trim().lowercase()
                if (normalized.isNotEmpty()
                    && normalized !in SKIPPED_EXTRA_HEADERS
                    && !normalized.startsWith("proxy-")
                    && !normalized.startsWith("sec-")
                    && (!cloakPage || normalized !in CLOAK_PAGE_SKIPPED_HEADERS)
                ) {
                    out[name] = value
                }
            }
            return out
        }

        internal fun parseCdpCookie(obj: JsonObject): Cookie? {
            val name = obj.get("name")?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val value = obj.get("value")?.asString ?: return null
            val rawDomain = obj.get("domain")?.asString?.trim().orEmpty()
            val hostOnly = !rawDomain.startsWith(".")
            val domain = rawDomain.trimStart('.').lowercase()
            if (domain.isEmpty()) return null
            val path = obj.get("path")?.asString?.takeIf { it.startsWith("/") } ?: "/"
            val secure = obj.get("secure")?.asBoolean == true
            val httpOnly = obj.get("httpOnly")?.asBoolean == true
            val session = obj.get("session")?.asBoolean == true
            val expiresSec = obj.get("expires")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asDouble ?: -1.0
            val sameSite = obj.get("sameSite")?.asString?.trim()?.takeIf { it.isNotEmpty() }
            return runCatching {
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .apply { if (hostOnly) hostOnlyDomain(domain) else domain(domain) }
                    .path(path)
                    .apply {
                        if (secure) secure()
                        if (httpOnly) httpOnly()
                        if (sameSite != null) sameSite(sameSite)
                        if (!session && expiresSec > 0.0) {
                            val millis = (expiresSec * 1000.0).toLong().coerceAtMost(MAX_COOKIE_EXPIRES_MS)
                            expiresAt(millis)
                        }
                    }
                    .build()
            }.getOrNull()
        }

        internal fun jsStringLiteral(value: String): String =
            JsonPrimitive(value).toString()
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
    }

    /**
     * 最小化的 CDP WebSocket 连接
     */
    internal class CdpCommandException(message: String) : RuntimeException(message)

    internal class CdpConnection(url: String, hostHeader: String? = null) {
        private val idGen = AtomicInteger(1)
        private val state = Any()
        private val pending = mutableMapOf<Int, CompletableDeferred<JsonObject>>()
        private val listeners = mutableMapOf<String, MutableList<(String, JsonObject) -> Unit>>()
        private val opened = CompletableDeferred<Unit>()
        private val terminated = CompletableDeferred<Throwable>()
        val disconnected: kotlinx.coroutines.Deferred<Throwable> get() = terminated
        private var failure: Throwable? = null

        @Volatile
        var isOpen = false
            private set

        // 单独的客户端：引擎的 okHttpClient 带有改写请求 / 响应的拦截器（UA、Cookie 等），
        // 会破坏 WebSocket 连接（报错 “Web Socket socket missing: bad interceptor?”）
        private companion object {
            val client = OkHttpClient.Builder()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        private val ws: WebSocket = client.newWebSocket(Request.Builder().url(url).apply { hostHeader?.let { header("Host", it) } }.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(state) {
                    if (failure != null) return
                    isOpen = true
                    opened.complete(Unit)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
                val id = msg.get("id")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
                if (id != null) {
                    val d = synchronized(state) { pending.remove(id) } ?: return
                    val result = runCatching {
                        msg.getAsJsonObject("error")?.let { throw CdpCommandException("CDP: " + it.get("message")?.asString) }
                        msg.getAsJsonObject("result") ?: JsonObject()
                    }
                    result.fold(d::complete, d::completeExceptionally)
                } else {
                    runCatching {
                        val method = msg.get("method")?.asString ?: return
                        val session = msg.get("sessionId")?.asString ?: ""
                        val params = msg.getAsJsonObject("params") ?: JsonObject()
                        val callbacks = synchronized(state) { listeners[session]?.toList().orEmpty() }
                        callbacks.forEach { runCatching { it(method, params) } }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(t)
                response?.close()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                finish(IllegalStateException("CDP 连接已断开 ($code)"))
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(IllegalStateException("CDP 连接已断开 ($code)"))
            }
        })

        suspend fun awaitOpen() = withTimeout(10_000) { opened.await() }

        private fun message(id: Int, method: String, params: JsonObject, sessionId: String?) =
            JsonObject().apply {
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
                sessionId?.let { addProperty("sessionId", it) }
            }
        fun sendAsync(method: String, params: JsonObject, sessionId: String? = null) {
            if (!isOpen) return
            if (!ws.send(message(idGen.getAndIncrement(), method, params, sessionId).toString())) close()
        }

        suspend fun send(method: String, params: JsonObject = JsonObject(), sessionId: String? = null): JsonObject {
            currentCoroutineContext().ensureActive()
            val id = idGen.getAndIncrement()
            val reply = CompletableDeferred<JsonObject>()
            synchronized(state) {
                failure?.let { throw it }
                check(isOpen) { "CDP 连接尚未打开" }
                pending[id] = reply
            }
            try {
                if (!ws.send(message(id, method, params, sessionId).toString())) close()
                return withTimeout(30_000) { reply.await() }
            } finally {
                synchronized(state) { pending.remove(id) }
            }
        }

        fun addListener(session: String, l: (String, JsonObject) -> Unit) {
            synchronized(state) {
                failure?.let { throw it }
                listeners.getOrPut(session) { mutableListOf() }.add(l)
            }
        }

        fun removeListener(session: String, l: (String, JsonObject) -> Unit) {
            synchronized(state) {
                val callbacks = listeners[session] ?: return
                callbacks.remove(l)
                if (callbacks.isEmpty()) listeners.remove(session)
            }
        }

        private fun finish(cause: Throwable) {
            val outstanding = synchronized(state) {
                if (failure != null) return
                failure = cause
                isOpen = false
                listeners.clear()
                pending.values.toList().also { pending.clear() }
            }
            opened.completeExceptionally(cause)
            outstanding.forEach { it.completeExceptionally(cause) }
            terminated.complete(cause)
        }

        fun close() {
            finish(IllegalStateException("CDP 连接已断开"))
            ws.cancel()
        }
    }
}
