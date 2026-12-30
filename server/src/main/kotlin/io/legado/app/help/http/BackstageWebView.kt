package io.legado.app.help.http

import io.legado.app.data.entities.BaseSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.exception.UnsupportedOnServerException
import io.legado.app.help.CacheManager
import io.legado.app.help.SourceUiJs
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.SourceCookieScope
import io.legado.app.help.engine.SourcePageCookies
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.engine.withFallbackCookieHeader
import io.legado.app.model.Debug
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

private class WebViewBridgeDepth(val depth: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WebViewBridgeDepth>
}

/**
 * 替代 Android 后台 WebView。
 * 配置了无头浏览器（[Engine.webViewProvider]）时交给浏览器执行；
 * 否则退化为普通 HTTP 请求（无法执行页面 js）。
 */
class BackstageWebView(
    private val url: String? = null,
    private val html: String? = null,
    private val encode: String? = null,
    private val tag: String? = null,
    private val headerMap: Map<String, String>? = null,
    private val sourceRegex: String? = null,
    private val overrideUrlRegex: String? = null,
    private val javaScript: String? = null,
    /** 阅读的 WebView 缓存优先选项，网页版无意义，保留参数以兼容 */
    private val cacheFirst: Boolean = false,
    private val delayTime: Long = 0,
    private val timeout: Long? = null,
    private val result: String? = null,
    private val isRule: Boolean = false,
    /** 服务端新增：用于选择代理（与书源的 HTTP 请求走同一出口） */
    private val source: BaseSource? = null,
    private val ruleProxy: String? = null,
) {

    suspend fun getStrResponse(): StrResponse {
        val provider = Engine.webViewProvider
        val proxy = io.legado.web.security.ProxyResolver.resolve(source, url, ruleProxy)
        if (provider != null) {
            proxy?.let { io.legado.web.security.NetworkGuard.checkHost(it.host) }
            val currentEngineCtx = EngineContext.current
            val userId = currentEngineCtx?.userId ?: 0L
            val scope = source?.cookieScope()
            val targetUrl = url?.substringBefore(",{")?.trim()?.toHttpUrlOrNull()
            val storedCookie = url?.let { CookieStore.getCookie(it) }.orEmpty()
            val scopedCookies = if (userId > 0L && scope != null && targetUrl != null) {
                SourcePageCookies.matching(userId, scope, targetUrl)
            } else {
                emptyList()
            }
            val explicitHeaderCookie = headerMap?.entries
                ?.firstOrNull { it.key.trim().equals("Cookie", ignoreCase = true) }
                ?.value
            val mergedStored = scopedCookies.withFallbackCookieHeader(storedCookie)
            val requestCookie = CookieManager.mergeCookies(mergedStored, explicitHeaderCookie)
                ?.takeIf { it.isNotBlank() }
            val scopedNames = scopedCookies.mapTo(hashSetOf()) { it.name }
            val seededUnscoped = CookieStore.cookieToMap(
                CookieManager.mergeCookies(storedCookie, explicitHeaderCookie).orEmpty()
            ).filterKeys { it !in scopedNames }
            val depth = coroutineContext[WebViewBridgeDepth]?.depth ?: 0
            val bridge = if (isRule && !html.isNullOrEmpty() && source != null) {
                SourceRuleBridge(source, currentEngineCtx, depth)
            } else {
                null
            }
            val response = provider.load(
                WebViewProvider.Request(
                    url = url,
                    html = html,
                    javaScript = javaScript,
                    headerMap = headerMap,
                    sourceRegex = sourceRegex,
                    overrideUrlRegex = overrideUrlRegex,
                    delayTime = delayTime,
                    cookie = requestCookie,
                    proxyServer = proxy?.toChrome(),
                    proxyUser = proxy?.user,
                    proxyPass = proxy?.pass,
                    proxySites = proxy?.sites,
                    timeout = timeout,
                    ruleResult = result,
                    isRule = isRule,
                    ruleBridge = bridge,
                )
            )
            if (userId > 0L && scope != null && response.responseCookies.isNotEmpty()) {
                persistScopedCookies(userId, scope, response.responseCookies, seededUnscoped)
            }
            return StrResponse(response.url, response.body)
        }
        if (!sourceRegex.isNullOrBlank() || !overrideUrlRegex.isNullOrBlank()) {
            throw UnsupportedOnServerException("webView 资源嗅探（未配置无头浏览器）")
        }
        Debug.log(tag, "⇒未配置无头浏览器，webView 退化为普通请求，页面 js 不会执行")
        if (!html.isNullOrEmpty()) {
            return StrResponse(url ?: "http://localhost/", html)
        }
        val targetUrl = url?.substringBefore(",{")?.trim()
            ?: throw UnsupportedOnServerException("webView 无 url 与 html")
        return getProxyClient(proxy?.toLegado()).newCallStrResponse {
            source?.cookieScope()?.let { tag(SourceCookieScope::class.java, it) }
            headerMap?.let { addHeaders(it) }
            url(targetUrl)
        }
    }

    /**
     * 仅将本次 WebView 访问新写入或变更的 Cookie 保存到当前账号 + 书源 + 目标主机隔离桶，
     * 避免把旧版全局 Cookie 复制进隔离桶，也不跨账号、跨书源或跨无关域名共享。
     */
    internal companion object {
        private const val MAX_BRIDGE_VALUE_CHARS = 512 * 1024

        fun persistScopedCookies(
            userId: Long,
            scope: SourceCookieScope,
            groups: List<WebViewProvider.ScopedCookies>,
            seededUnscoped: Map<String, String>,
        ) {
            for (group in groups) {
                val existingNames by lazy {
                    SourcePageCookies.matching(userId, scope, group.url).mapTo(hashSetOf()) { it.name }
                }
                val changed = group.cookies.filter { cookie ->
                    val seededValue = seededUnscoped[cookie.name]
                    seededValue == null || seededValue != cookie.value || cookie.name in existingNames
                }
                if (changed.isNotEmpty()) {
                    SourcePageCookies.save(userId, scope, group.url, changed)
                }
            }
        }
    }

    private class SourceRuleBridge(
        private val source: BaseSource,
        private val engineContext: EngineContext?,
        private val bridgeDepth: Int,
    ) : WebViewProvider.RuleBridge {

        private inline fun <T> withEngine(block: () -> T): T = EngineContext.with(engineContext, block)

        override fun sourceSnapshot(): WebViewProvider.SourceSnapshot = withEngine {
            val rawVar = source.getVariable()
            val mergedVars = LinkedHashMap<String, String>()
            GSON.fromJsonObject<Map<String, Any?>>(rawVar).getOrNull()
                ?.forEach { (k, v) -> if (v != null) mergedVars[k] = v.toString() }
            val userId = engineContext?.userId ?: EngineContext.currentUserId
            Engine.store.listCacheByPrefix(userId, "v_${source.getKey()}_", limit = 64)
                .forEach { (k, v) -> mergedVars[k] = v }
            WebViewProvider.SourceSnapshot(
                key = source.getKey(),
                tag = source.getTag(),
                variable = rawVar,
                variables = mergedVars,
                loginHeader = source.getLoginHeader().orEmpty(),
            )
        }

        override fun getSourceVariable(key: String): String = withEngine {
            source.get(key)
        }

        override fun putSourceVariable(key: String, value: String?) {
            withEngine {
                if (key.isNotBlank() && key.length <= 256) {
                    source.put(key, value.orEmpty().take(MAX_BRIDGE_VALUE_CHARS))
                }
            }
        }

        override fun setSourceVariable(value: String?) {
            withEngine {
                source.setVariable(value?.take(MAX_BRIDGE_VALUE_CHARS))
            }
        }

        override fun cacheGet(key: String): String? = withEngine {
            if (key.isBlank() || key.length > 256) null else CacheManager.get(key)
        }

        override fun cacheGetMemory(key: String): String? = withEngine {
            if (key.isBlank() || key.length > 256) null else CacheManager.getFromMemory(key)?.toString()
        }

        override fun cachePut(key: String, value: String, saveTime: Int) {
            withEngine {
                if (key.isNotBlank() && key.length <= 256) {
                    CacheManager.put(key, value.take(MAX_BRIDGE_VALUE_CHARS), saveTime.coerceAtLeast(0))
                }
            }
        }

        override fun cachePutMemory(key: String, value: String) {
            withEngine {
                if (key.isNotBlank() && key.length <= 256) {
                    CacheManager.putMemory(key, value.take(MAX_BRIDGE_VALUE_CHARS))
                }
            }
        }

        override fun cacheDelete(key: String) {
            withEngine {
                if (key.isNotBlank() && key.length <= 256) {
                    CacheManager.delete(key)
                }
            }
        }

        override fun cacheDeleteMemory(key: String) {
            withEngine {
                if (key.isNotBlank() && key.length <= 256) {
                    CacheManager.deleteMemory(key)
                }
            }
        }

        override fun toast(msg: String?) {
            withEngine {
                SourceUiJs(source).toast(msg)
            }
        }

        override fun log(msg: String?) {
            withEngine {
                SourceUiJs(source).log(msg)
            }
        }

        override suspend fun request(funName: String, params: List<String?>): String {
            val ctx = (engineContext ?: EmptyCoroutineContext) + WebViewBridgeDepth(bridgeDepth + 1)
            return withContext(ctx) {
                val p0 = params.getOrNull(0)
                val p1 = params.getOrNull(1)
                val p2 = params.getOrNull(2)
                val p3 = params.getOrNull(3)
                val p4 = params.getOrNull(4)
                val p5 = params.getOrNull(5)
                val js = SourceUiJs(source)
                when (funName) {
                    "run" -> AnalyzeRule(source = source)
                        .setCoroutineContext(coroutineContext)
                        .evalJS(p0 ?: throw NoStackTraceException("error null"))
                        ?.toString()
                        .orEmpty()
                    "ajaxAwait" -> js.ajax(
                        p0 ?: throw NoStackTraceException("error url null"),
                        p1?.toLongOrNull(),
                    ).orEmpty()
                    "connectAwait" -> js.connect(
                        p0 ?: throw NoStackTraceException("error url null"),
                        p1,
                        p2?.toLongOrNull(),
                    ).body.orEmpty()
                    "getAwait" -> js.get(
                        p0 ?: throw NoStackTraceException("error url null"),
                        p1 ?: "{}",
                        p2?.toIntOrNull(),
                    ).body()
                    "headAwait" -> GSON.toJson(
                        js.head(
                            p0 ?: throw NoStackTraceException("error url null"),
                            p1 ?: "{}",
                            p2?.toIntOrNull(),
                        ).headers()
                    )
                    "postAwait" -> js.post(
                        p0 ?: throw NoStackTraceException("error url null"),
                        p1 ?: "",
                        p2 ?: "{}",
                        p3?.toIntOrNull(),
                    ).body()
                    "webViewAwait" -> {
                        if (bridgeDepth >= 1) throw NoStackTraceException("不允许嵌套调用 webView")
                        withTimeout(15_000L) {
                            BackstageWebView(
                                url = p1,
                                html = p0,
                                javaScript = p2,
                                headerMap = source.getHeaderMap(true),
                                tag = source.getKey(),
                                source = source,
                                cacheFirst = p3.equals("true", ignoreCase = true),
                                timeout = 15_000L,
                            ).getStrResponse().body.orEmpty()
                        }
                    }
                    "webViewGetSourceAwait" -> {
                        if (bridgeDepth >= 1) throw NoStackTraceException("不允许嵌套调用 webView")
                        val regex = p3 ?: throw NoStackTraceException("error sourceRegex null")
                        withTimeout(15_000L) {
                            BackstageWebView(
                                url = p1,
                                html = p0,
                                javaScript = p2,
                                headerMap = source.getHeaderMap(true),
                                tag = source.getKey(),
                                source = source,
                                sourceRegex = regex,
                                cacheFirst = p4.equals("true", ignoreCase = true),
                                delayTime = p5?.toLongOrNull() ?: 0L,
                                timeout = 15_000L,
                            ).getStrResponse().body.orEmpty()
                        }
                    }
                    "decryptStrAwait" -> js.createSymmetricCrypto(
                        p0 ?: throw NoStackTraceException("error transformation null"),
                        p1 ?: throw NoStackTraceException("error key null"),
                        p2,
                    ).decryptStr(p3 ?: throw NoStackTraceException("error data null"))
                    "encryptBase64Await" -> js.createSymmetricCrypto(
                        p0 ?: throw NoStackTraceException("error transformation null"),
                        p1 ?: throw NoStackTraceException("error key null"),
                        p2,
                    ).encryptBase64(p3 ?: throw NoStackTraceException("error data null"))
                    "encryptHexAwait" -> js.createSymmetricCrypto(
                        p0 ?: throw NoStackTraceException("error transformation null"),
                        p1 ?: throw NoStackTraceException("error key null"),
                        p2,
                    ).encryptHex(p3 ?: throw NoStackTraceException("error data null"))
                    "createSignHexAwait" -> js.createSign(
                        p0 ?: throw NoStackTraceException("error algorithm null"),
                    ).setPublicKey(p1 ?: throw NoStackTraceException("error publicKey null"))
                        .setPrivateKey(p2 ?: throw NoStackTraceException("error privateKey null"))
                        .signHex(p3 ?: throw NoStackTraceException("error data null"))
                    "getStringAwait" -> AnalyzeRule(source = source)
                        .setCoroutineContext(coroutineContext)
                        .getString(p0, p1)
                    "getStringListAwait" -> GSON.toJson(
                        AnalyzeRule(source = source)
                            .setCoroutineContext(coroutineContext)
                            .getStringList(p0, p1)
                            .orEmpty()
                    )
                    "sourceGet" -> source.get(p0.orEmpty())
                    "cacheGet" -> p0?.let { cacheGet(it) }.orEmpty()
                    "cacheGetMemory" -> p0?.let { cacheGetMemory(it) }.orEmpty()
                    else -> throw NoStackTraceException("不支持的桥接方法: $funName")
                }
            }
        }
    }
}
