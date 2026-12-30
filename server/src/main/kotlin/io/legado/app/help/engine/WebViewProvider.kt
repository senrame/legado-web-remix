package io.legado.app.help.engine

import okhttp3.Cookie
import okhttp3.HttpUrl

/**
 * 代替 Android BackstageWebView 的无头浏览器接口
 */
interface WebViewProvider {

    data class SourceSnapshot(
        val key: String,
        val tag: String,
        val variable: String,
        val variables: Map<String, String>,
        val loginHeader: String,
    )

    /**
     * 规则模式（@webjs:）下暴露给受控页面的轻量 JSBridge（对应 Android WebJsExtensions），
     * 严格按当前账号与当前书源隔离执行。
     */
    interface RuleBridge {
        fun sourceSnapshot(): SourceSnapshot
        fun getSourceVariable(key: String): String
        fun putSourceVariable(key: String, value: String?)
        fun setSourceVariable(value: String?)
        fun cacheGet(key: String): String?
        fun cacheGetMemory(key: String): String?
        fun cachePut(key: String, value: String, saveTime: Int)
        fun cachePutMemory(key: String, value: String)
        fun cacheDelete(key: String)
        fun cacheDeleteMemory(key: String)
        fun toast(msg: String?)
        fun log(msg: String?)
        suspend fun request(funName: String, params: List<String?>): String
    }

    data class Request(
        val url: String?,
        val html: String?,
        val javaScript: String?,
        val headerMap: Map<String, String>?,
        val sourceRegex: String? = null,
        val overrideUrlRegex: String? = null,
        val delayTime: Long = 0,
        val cookie: String? = null,
        /** 浏览器使用的代理（type://host:port），与书源的 HTTP 请求走同一出口 */
        val proxyServer: String? = null,
        val proxyUser: String? = null,
        val proxyPass: String? = null,
        /** 管理员代理只能用于的网站，其他网站的请求被拦掉；null = 不限制 */
        val proxySites: List<String>? = null,
        /** 网站验证模式：等待质询页通过（页面不再是质询页）后返回 Cookie 与 User-Agent */
        val challenge: Boolean = false,
        /** 页面执行总超时（毫秒）；null 表示使用默认值 */
        val timeout: Long? = null,
        /** @webjs: 规则模式下注入到页面 window.result 的上一步解析结果 */
        val ruleResult: String? = null,
        /** 是否为 @webjs: 规则模式（仅规则模式注入 window.result 与 ruleBridge） */
        val isRule: Boolean = false,
        /** @webjs: 规则模式下的受控桥接对象；普通网页加载始终为 null */
        val ruleBridge: RuleBridge? = null,
    )

    data class FetchRequest(
        val url: String,
        val method: String = "GET",
        val headerMap: Map<String, String> = emptyMap(),
        val body: ByteArray? = null,
        val contentType: String? = null,
        val cookie: String? = null,
        val proxyServer: String? = null,
        val proxyUser: String? = null,
        val proxyPass: String? = null,
        val proxySites: List<String>? = null,
        val timeout: Long? = null,
    )

    data class FetchResult(
        val status: Int,
        val url: String,
        val body: ByteArray,
        val contentType: String? = null,
        val responseCookies: List<ScopedCookies> = emptyList(),
    )

    data class ScopedCookies(
        val url: HttpUrl,
        val cookies: List<Cookie>,
    )

    data class Result(
        /** 最终地址 */
        val url: String,
        /** js 执行结果 / 页面源码 / 匹配到的资源地址 */
        val body: String,
        /** 网站验证模式：页面的 Cookie（name=value; ...） */
        val cookies: String? = null,
        /** 网站验证模式：浏览器的 User-Agent */
        val userAgent: String? = null,
        /** 普通 / 嗅探模式：页面本次访问或捕获的目标地址对应的结构化 Cookie */
        val responseCookies: List<ScopedCookies> = emptyList(),
    )

    suspend fun load(request: Request): Result

    /** 该地址是否配置了可用的 Cloak 浏览器且适合作为强指纹站点 HTTP 回退通道 */
    fun supportsCloakFetch(url: String?, userId: Long = EngineContext.currentUserId): Boolean = false

    /** 通过 Cloak 浏览器的原生网络栈发起同源 fetch（获取真实 Chromium TLS/H2/H3 指纹） */
    suspend fun fetchViaCloak(request: FetchRequest): FetchResult {
        throw UnsupportedOperationException("Cloak fetch not supported")
    }
}
