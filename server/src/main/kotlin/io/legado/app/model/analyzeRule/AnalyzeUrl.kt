package io.legado.app.model.analyzeRule

import io.legado.app.utils.AndroidBase64 as Base64
import cn.hutool.core.codec.PercentCodec
import cn.hutool.core.net.RFC3986
import cn.hutool.core.util.HexUtil
import com.google.gson.annotations.SerializedName
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.AppConst.UA_NAME
import io.legado.app.constant.AppPattern
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.EngineContext.RequestActivity
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.CacheManager
import io.legado.app.help.ConcurrentRateLimiter
import io.legado.app.help.JsExtensions
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.BackstageWebView
import io.legado.app.help.http.CookieManager
import io.legado.app.help.http.CookieManager.mergeCookies
import io.legado.app.help.http.CookieStore
import io.legado.app.help.engine.SourceCookieScope
import io.legado.app.help.engine.SourcePageCookies
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.engine.sourceScriptCookies
import io.legado.app.help.engine.withFallbackCookieHeader
import io.legado.app.help.http.RequestMethod
import io.legado.app.help.http.StrResponse
import io.legado.app.help.http.addHeaders
import io.legado.app.help.http.get
import io.legado.app.help.http.getProxyClient
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.postForm
import io.legado.app.help.http.postJson
import io.legado.app.help.http.postMultipart
import io.legado.app.help.source.getShareScope
import io.legado.app.help.source.getSharedGlobalStateKey
import io.legado.app.model.Debug
import io.legado.app.model.SharedJsScope
import io.legado.app.utils.EncoderUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.GSONStrict
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.get
import io.legado.app.utils.isJson
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isXml
import io.legado.app.utils.stackTraceStr
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.regex.Pattern
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.max

/**
 * Created by GKF on 2018/1/24.
 * 搜索URL规则解析
 */
@Suppress("unused", "MemberVisibilityCanBePrivate")
class AnalyzeUrl(
    private val mUrl: String,
    private val key: String? = null,
    private val page: Int? = null,
    private val speakText: String? = null,
    private val speakSpeed: Int? = null,
    private var baseUrl: String = "",
    private val source: BaseSource? = null,
    private val ruleData: RuleDataInterface? = null,
    private val chapter: BookChapter? = null,
    private val readTimeout: Long? = null,
    private val callTimeout: Long? = null,
    private var coroutineContext: CoroutineContext = EmptyCoroutineContext,
    headerMapF: Map<String, String>? = null,
    hasLoginHeader: Boolean = true,
    private val infoMap: MutableMap<String, String>? = null,
    private val extraParams: Map<String, String>? = null
) : JsExtensions {
    constructor(mUrl: String) : this(mUrl, null)

    var ruleUrl = ""
        private set
    var url: String = ""
        private set
    var type: String? = null
        private set
    val headerMap = LinkedHashMap<String, String>()
    private var body: String? = null
    var urlNoQuery: String = ""
        private set
    private var encodedForm: String? = null
    private var encodedQuery: String? = null
    private var charset: String? = null
    private var method = RequestMethod.GET
    private var proxy: String? = null

    /** 服务端新增：规则里写的 proxy（远程浏览器与书源请求走同一出口） */
    fun ruleProxy(): String? = proxy
    private var readTimeoutMs: Long? = readTimeout
    private var callTimeoutMs: Long? = callTimeout
    private var urlTimeoutConfigured: Boolean = false
    private var followRedirects: Boolean? = null
    private var retry: Int = 0
    private var useWebView: Boolean = false
    private var webJs: String? = null
    private var bodyJs: String? = null
    private var dnsIp: String? = null
    private val enabledCookieJar = source?.enabledCookieJar == true
    private val cookieScope = source?.cookieScope()
    private val domain: String
    private var webViewDelayTime: Long = 0
    private val concurrentRateLimiter = ConcurrentRateLimiter(source)

    // 服务器ID
    var serverID: Long? = null
        private set

    init {
        coroutineContext = coroutineContext.minusKey(ContinuationInterceptor)
        val urlMatcher = paramPattern.matcher(baseUrl)
        if (urlMatcher.find()) baseUrl = baseUrl.substring(0, urlMatcher.start())
        (headerMapF ?: runScriptWithContext(coroutineContext) {
            source?.getHeaderMap(hasLoginHeader && isLoginHeaderSite(mUrl))
        })?.let {
            it.forEach { (k, v) -> putHeaderCaseInsensitive(k, v) }
            headerMap.entries.firstOrNull { entry -> entry.key.equals("proxy", ignoreCase = true) }?.let { entry ->
                proxy = entry.value
                headerMap.remove(entry.key)
            }
        }
        initUrl()
        val sourceKey = source?.getKey()
        domain = sourceKey?.takeIf { NetworkUtils.getBaseUrl(it) == null }
            ?: NetworkUtils.getSubDomain(url)
    }

    /**
     * 登录头(token/Authorization 等认证信息)只发送给书源同站请求。
     * 封面等资源常托管在第三方 CDN,跨域携带认证头会被对方风控拦截;
     * 与 cookie 的域处理保持同一粒度(按二级域名对齐)。
     * 相对链接按 baseUrl 判定;无法判定域名时保持原有行为(仍附加登录头)。
     * 注意:此处以初始 URL 判定,@js 重写后的跨域跳转不在此保护范围内,
     * 需要跨域携带认证头的场景可经 urlOption headers 显式指定。
     */
    private fun isLoginHeaderSite(url: String): Boolean {
        val source = this.source ?: return true
        val sourceDomain = NetworkUtils.getSubDomainOrNull(source.getKey()) ?: return true
        val target = url.takeIf { it.startsWith("http", true) }
            ?: baseUrl.takeIf { it.isNotBlank() }
            ?: return true
        val targetDomain = NetworkUtils.getSubDomainOrNull(target) ?: return true
        return targetDomain.equals(sourceDomain, ignoreCase = true)
    }

    /**
     * 处理url
     */
    fun initUrl() {
        ruleUrl = mUrl
        //执行@js,<js></js>
        analyzeJs()
        //替换参数
        replaceKeyPageJs()
        //处理URL
        analyzeUrl()
    }

    /**
     * 执行@js,<js></js>
     */
    private fun analyzeJs() {
        var start = 0
        val jsMatcher = AppPattern.JS_PATTERN.matcher(ruleUrl)
        var result = ruleUrl
        while (jsMatcher.find()) {
            if (jsMatcher.start() > start) {
                ruleUrl.substring(start, jsMatcher.start()).trim().let {
                    if (it.isNotEmpty()) {
                        result = it.replace("@result", result)
                    }
                }
            }
            result = evalJS(jsMatcher.group(2) ?: jsMatcher.group(1), result).toString()
            start = jsMatcher.end()
        }
        if (ruleUrl.length > start) {
            ruleUrl.substring(start).trim().let {
                if (it.isNotEmpty()) {
                    result = it.replace("@result", result)
                }
            }
        }
        ruleUrl = result
    }

    /**
     * 替换关键字,页数,JS
     */
    private fun replaceKeyPageJs() { //先替换内嵌规则再替换页数规则，避免内嵌规则中存在大于小于号时，规则被切错
        //js
        if (ruleUrl.contains("{{") && ruleUrl.contains("}}")) {
            val analyze = RuleAnalyzer(ruleUrl) //创建解析
            //替换所有内嵌{{js}}
            val url = analyze.innerRule("{{", "}}") {
                val jsEval = evalJS(it) ?: ""
                when (jsEval) {
                    is String -> jsEval
                    is Double if jsEval % 1.0 == 0.0 -> String.format("%.0f", jsEval)
                    else -> jsEval.toString()
                }
            }
            if (url.isNotEmpty()) ruleUrl = url
        }
        //page
        page?.let { ruleUrl = replacePageOptions(ruleUrl, it) }
    }

    /**
     * 解析Url
     */
    private fun analyzeUrl() {
        //replaceKeyPageJs已经替换掉额外内容，此处url是基础形式，可以直接切首个‘,’之前字符串。
        val urlMatcher = paramPattern.matcher(ruleUrl)
        val urlNoOption =
            if (urlMatcher.find()) ruleUrl.substring(0, urlMatcher.start()) else ruleUrl
        url = NetworkUtils.getAbsoluteURL(baseUrl, urlNoOption)
        NetworkUtils.getBaseUrl(url)?.let {
            baseUrl = it
        }
        if (urlNoOption.length != ruleUrl.length) {
            val urlOptionStr = ruleUrl.substring(urlMatcher.end())
            val urlOption = decodeOptions(urlOptionStr) { log("链接参数 JSON 格式不规范，请改为规范格式") }
            urlOption?.let { option ->
                option.getMethod()?.let {
                    method = when (it.uppercase()) {
                        "POST" -> RequestMethod.POST
                        "HEAD" -> RequestMethod.HEAD
                        else -> RequestMethod.GET
                    }
                }
                option.getHeaderMap()?.forEach { entry ->
                    putHeaderCaseInsensitive(entry.key.toString(), entry.value.toString())
                }
                option.getBody()?.let {
                    body = it
                }
                type = option.getType()
                charset = option.getCharset()
                retry = option.getRetry()
                useWebView = option.useWebView()
                webJs = option.getWebJs()
                bodyJs = option.getBodyJs()
                option.getTimeout()?.let {
                    readTimeoutMs = it
                    urlTimeoutConfigured = true
                }
                followRedirects = option.getFollowRedirects()
                dnsIp = option.getDnsIp()
                option.getJs()?.let { jsStr ->
                    evalJS(jsStr, url)?.toString()?.let {
                        url = it
                    }
                }
                serverID = option.getServerID()
                webViewDelayTime = max(0, option.getWebViewDelayTime() ?: 0)
            }
        }
        urlNoQuery = url
        when (method) {
            RequestMethod.POST -> body?.let {
                if (!it.isJson() && !it.isXml() && headerMap["Content-Type"].isNullOrEmpty()) {
                    analyzeFields(it)
                }
            }

            else -> {
                val pos = url.indexOf('?')
                if (pos != -1) {
                    analyzeQuery(url.substring(pos + 1))
                    urlNoQuery = url.substring(0, pos)
                }
            }
        }
    }

    /**
     * 解析QueryMap <key>=<value>
     * name=
     * name=name
     * name=<BASE64> eg name=bmFtZQ==
     */
    private fun analyzeFields(fieldsTxt: String) {
        encodedForm = encodeParams(fieldsTxt, charset, false)
    }

    private fun analyzeQuery(query: String) {
        encodedQuery = encodeParams(query, charset, true)
    }

    private fun encodeParams(params: String, charset: String?, isQuery: Boolean): String {
        val checkEncoded = charset.isNullOrEmpty()
        val charset = when {
            charset.isNullOrEmpty() -> Charsets.UTF_8
            charset == "escape" -> null
            else -> charset(charset)
        }
        if (isQuery && charset != null) {
            if (NetworkUtils.encodedQuery(params)) {
                return params
            }
            return queryEncoder.encode(params, charset)
        }
        val len = params.length
        val sb = StringBuilder()
        var pos = 0
        while (pos <= len) {
            if (sb.isNotEmpty()) {
                sb.append("&")
            }
            var ampOffset = params.indexOf("&", pos)
            if (ampOffset == -1) {
                ampOffset = len
            }
            val eqOffset = params.indexOf("=", pos)
            val key: String
            val value: String?
            if (eqOffset == -1 || eqOffset > ampOffset) {
                key = params.substring(pos, ampOffset)
                value = null
            } else {
                key = params.substring(pos, eqOffset)
                value = params.substring(eqOffset + 1, ampOffset)
            }
            sb.appendEncoded(key, checkEncoded, charset)
            if (value != null) {
                sb.append("=")
                sb.appendEncoded(value, checkEncoded, charset)
            }
            pos = ampOffset + 1
        }
        return sb.toString()
    }

    private fun StringBuilder.appendEncoded(
        value: String,
        checkEncoded: Boolean,
        charset: Charset?
    ) {
        if (checkEncoded && NetworkUtils.encodedForm(value)) {
            append(value)
        } else if (charset == null) {
            append(EncoderUtils.escape(value))
        } else {
            append(URLEncoder.encode(value, charset))
        }
    }


    /**
     * 执行JS
     */
    fun evalJS(jsStr: String, result: Any? = null): Any? {
        val bindings = buildScriptBindings { bindings ->
            bindings["java"] = this
            bindings["baseUrl"] = baseUrl
            bindings["cookie"] = sourceScriptCookies(source)
            bindings["cache"] = CacheManager
            bindings["page"] = page
            bindings["key"] = key
            bindings["speakText"] = speakText
            bindings["speakSpeed"] = speakSpeed
            bindings["book"] = ruleData as? Book
            bindings["source"] = source
            bindings["result"] = result
            extraParams?.forEach { (name, value) ->
                bindings[name] = if (name == "page") value.toIntOrNull() ?: value else value
            }
            bindings["infoMap"] = infoMap
        }
        val sharedGlobalStateKey = source?.getSharedGlobalStateKey()
        val sharedScope = source?.getShareScope(coroutineContext, sharedGlobalStateKey)
            ?: SharedJsScope.getCryptoScope(source ?: this, coroutineContext)
        val scope = if (sharedScope == null) {
            RhinoScriptEngine.getRuntimeScope(bindings)
        } else {
            bindings.apply {
                chainTo(sharedScope, sharedGlobalStateKey)
            }
        }
        return RhinoScriptEngine.eval(jsStr, scope, coroutineContext)
    }

    fun put(key: String, value: String): String {
        if (key == "bookName" || key == "title") {
            Debug.log("≡变量 $key 在特定情况下会被覆盖，建议使用其他键名")
        }
        chapter?.putVariable(key, value)
            ?: ruleData?.putVariable(key, value)
        return value
    }

    fun get(key: String): String {
        extraParams?.get(key)?.let { return it }
        when (key) {
            "bookName" -> (ruleData as? Book)?.let {
                return it.name
            }

            "title" -> chapter?.let {
                return it.title
            }
        }
        return chapter?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ruleData?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    /**
     * 访问网站,返回StrResponse
     */
    suspend fun getStrResponseAwait(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
        isTest: Boolean = false,
        skipRateLimit: Boolean = false
    ): StrResponse {
        if (type != null) {
            return StrResponse(url, HexUtil.encodeHexStr(getByteArrayAwait()))
        }
        if (skipRateLimit) {
            return executeStrRequest(jsStr, sourceRegex, useWebView, isTest)
        }
        concurrentRateLimiter.withLimit {
            return executeStrRequest(jsStr, sourceRegex, useWebView, isTest)
        }
    }

    private suspend fun executeStrRequest(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
        isTest: Boolean = false
    ): StrResponse {
        setCookie()
        val startTime = System.currentTimeMillis()
        val strResponse: StrResponse
        val context = EngineContext.current
        val activity = context?.onRequestActivity
        val usingWebView = this.useWebView && useWebView
        try {
            activity?.invoke(if (usingWebView && method != RequestMethod.POST) RequestActivity.browser else RequestActivity.http, null)
            if (usingWebView) {
                strResponse = when (method) {
                    RequestMethod.POST -> {
                        applyChallengeUserAgent()
                        val res = getClient().newCallStrResponse(retry) {
                            tag(SourceCookieScope::class.java, cookieScope)
                            addHeaders(headerMap)
                            url(urlNoQuery)
                            if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                                postForm(encodedForm ?: "")
                            } else {
                                postJson(body)
                            }
                        }
                        if (shouldReturnRedirectBeforeWebView(followRedirects, res.raw.code)) {
                            res
                        } else {
                            activity?.invoke(RequestActivity.browser, null)
                            BackstageWebView(
                                url = res.url,
                                html = res.body,
                                tag = source?.getKey(),
                                source = source,
                                ruleProxy = proxy,
                                javaScript = webJs ?: jsStr,
                                sourceRegex = sourceRegex,
                                headerMap = headerMap,
                                delayTime = webViewDelayTime
                            ).getStrResponse()
                        }
                    }

                    else -> BackstageWebView(
                        url = url,
                        tag = source?.getKey(),
                        source = source,
                        ruleProxy = proxy,
                        javaScript = webJs ?: jsStr,
                        sourceRegex = sourceRegex,
                        headerMap = headerMap,
                        delayTime = webViewDelayTime
                    ).getStrResponse()
                }
            } else {
                var usedCloak = false
                val first = try {
                    httpStrRequest()
                } catch (e: java.io.IOException) {
                    if ((e is javax.net.ssl.SSLException || e is java.net.SocketException) && canUseCloakFetch()) {
                        usedCloak = true
                        activity?.invoke(RequestActivity.browser, null)
                        cloakHttpStrRequest()
                    } else {
                        throw e
                    }
                }
                strResponse = if (io.legado.web.webview.ChallengeSolver.isChallenge(first.raw, first.body)) {
                    val fastRetried = solveStaticJsCookieGate(first, viaCloak = usedCloak)
                    if (!io.legado.web.webview.ChallengeSolver.isChallenge(fastRetried.raw, fastRetried.body) &&
                        !isAntiBotStatus(fastRetried.code())
                    ) {
                        fastRetried
                    } else {
                        activity?.invoke(RequestActivity.verification, fastRetried.code())
                        val challengeUrl = challengeEntryUrl()
                        val autoSolved = io.legado.web.webview.ChallengeSolver.solve(source, challengeUrl, proxy)
                        val manualSolved = !autoSolved && manualChallenge(challengeUrl)
                        val solved = autoSolved || manualSolved
                        val retried = if (solved) {
                            refreshChallengeCookies()
                            activity?.invoke(if (usedCloak) RequestActivity.browser else RequestActivity.http, null)
                            if (usedCloak) cloakHttpStrRequest() else httpStrRequest()
                        } else {
                            fastRetried
                        }
                        val afterCloak = if (isAntiBotStatus(retried.code()) && canUseCloakFetch()) {
                            activity?.invoke(RequestActivity.browser, null)
                            solveStaticJsCookieGate(cloakHttpStrRequest(), viaCloak = true)
                        } else {
                            retried
                        }
                        if (autoSolved && challengeUrl != url &&
                            io.legado.web.webview.ChallengeSolver.isChallenge(afterCloak.raw, afterCloak.body) &&
                            manualChallenge(url)
                        ) {
                            refreshChallengeCookies()
                            activity?.invoke(if (usedCloak) RequestActivity.browser else RequestActivity.http, null)
                            val fallback = if (usedCloak) cloakHttpStrRequest() else httpStrRequest()
                            if (isAntiBotStatus(fallback.code()) && canUseCloakFetch()) {
                                activity?.invoke(RequestActivity.browser, null)
                                solveStaticJsCookieGate(cloakHttpStrRequest(), viaCloak = true)
                            } else {
                                fallback
                            }
                        } else {
                            afterCloak
                        }
                    }
                } else if (isAntiBotStatus(first.code()) && canUseCloakFetch()) {
                    activity?.invoke(RequestActivity.browser, null)
                    solveStaticJsCookieGate(cloakHttpStrRequest(), viaCloak = true)
                } else {
                    first
                }
            }
            activity?.invoke(RequestActivity.response, strResponse.code())
            context?.checkResponse?.invoke(strResponse)
            val connectionTime = System.currentTimeMillis() - startTime
            strResponse.putCallTime(connectionTime.toInt())
            return strResponse
        } catch (e: Exception) {
            if (!isTest) {
                throw e
            }
            val errorCode = when (e) {
                is java.net.SocketTimeoutException -> -2  // 超时错误
                is java.net.UnknownHostException -> -3   // 未找到域名
                is java.net.ConnectException -> -4       // 连接被拒绝
                is java.net.SocketException -> -5        // Socket错误（包括连接重置）
                is javax.net.ssl.SSLException -> -6      // SSL证书或握手错误
                is java.io.InterruptedIOException -> {
                    if (e.message?.contains("timeout") == true) {
                        -1  // 超过设定时间
                    } else -7
                }
                else -> -7  // 其它错误
            }
            return StrResponse(url, e.message).apply {
                putCallTime(errorCode)
            }
        }
    }

    /**
     * 非 GET 请求（如 POST 搜索端点）触发人机验证时，优先打开同源 GET 首页而非直接请求 POST 端点，
     * 避免搜索端点返回 405/空页或触发更严格的搜索路径风控循环；拿到同域 cf_clearance 后再重放原请求。
     */
    internal fun challengeEntryUrl(): String {
        if (method == RequestMethod.GET) return url
        val parsed = url.substringBefore(",{").trim().toHttpUrlOrNull() ?: return url
        val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
            (parsed.scheme == "https" && parsed.port == 443)
        val origin = "${parsed.scheme.lowercase()}://${parsed.host}" +
            if (defaultPort) "" else ":${parsed.port}"
        return "$origin/"
    }

    /**
     * 自动通过网站验证失败时：交给用户在远程浏览器中手动通过（关闭窗口时 Cookie 写回书源请求），
     * 只在用户主动发起的操作中打开；没有可交互的页面时不处理
     */
    private fun manualChallenge(targetUrl: String = url): Boolean {
        val ctx = io.legado.app.help.engine.EngineContext.current ?: return false
        if (ctx.suppressUi || source == null) return false
        val handler = io.legado.app.help.source.SourceVerificationHelp.handler ?: return false
        val res = handler.getVerificationResult(source, targetUrl, "网站验证", true, null) ?: return false
        return res.second.isNotEmpty()
    }

    private fun isAntiBotStatus(code: Int): Boolean = code == 403 || code == 429 || code == 503

    private fun canUseCloakFetch(): Boolean {
        if (method != RequestMethod.GET && method != RequestMethod.POST) return false
        if (followRedirects == false || !dnsIp.isNullOrBlank()) return false
        val provider = io.legado.app.help.engine.Engine.webViewProvider ?: return false
        return provider.supportsCloakFetch(url, EngineContext.currentUserId)
    }

    /**
     * 强 TLS 指纹校验站点回退：复用已配置的 Cloak 浏览器原生网络栈发同源 GET/POST，
     * 保持账号/书源/域名级 Cookie 隔离、代理规则和编码解码一致。
     */
    private suspend fun cloakHttpStrRequest(): StrResponse {
        val provider = io.legado.app.help.engine.Engine.webViewProvider
            ?: throw IllegalStateException("Cloak 浏览器不可用")
        val resolvedProxy = io.legado.web.security.ProxyResolver.resolve(source, url, proxy)
        resolvedProxy?.let { io.legado.web.security.NetworkGuard.checkHost(it.host) }
        val userId = EngineContext.currentUserId
        val targetHttpUrl = url.substringBefore(",{").trim().toHttpUrlOrNull()
        val storedCookie = CookieStore.getCookie(url)
        val scopedCookies = if (userId > 0L && cookieScope != null && targetHttpUrl != null) {
            SourcePageCookies.matching(userId, cookieScope, targetHttpUrl)
        } else {
            emptyList()
        }
        val explicitHeaderCookie = headerMap.entries
            .firstOrNull { it.key.trim().equals("Cookie", ignoreCase = true) }
            ?.value
        val mergedStored = scopedCookies.withFallbackCookieHeader(storedCookie)
        val requestCookie = mergeCookies(mergedStored, explicitHeaderCookie)?.takeIf { it.isNotBlank() }
        val scopedNames = scopedCookies.mapTo(hashSetOf()) { it.name }
        val seededUnscoped = CookieStore.cookieToMap(
            mergeCookies(storedCookie, explicitHeaderCookie).orEmpty()
        ).filterKeys { it !in scopedNames }

        val browserReq = browserRequest()
        val fetchResult = provider.fetchViaCloak(
            io.legado.app.help.engine.WebViewProvider.FetchRequest(
                url = browserReq.url,
                method = browserReq.method,
                headerMap = headerMap,
                body = browserReq.body,
                contentType = browserReq.contentType,
                cookie = requestCookie,
                proxyServer = resolvedProxy?.toChrome(),
                proxyUser = resolvedProxy?.user,
                proxyPass = resolvedProxy?.pass,
                proxySites = resolvedProxy?.sites,
                timeout = callTimeoutMs ?: readTimeoutMs,
            )
        )
        if (userId > 0L && cookieScope != null && fetchResult.responseCookies.isNotEmpty()) {
            BackstageWebView.persistScopedCookies(userId, cookieScope, fetchResult.responseCookies, seededUnscoped)
        }
        if (fetchResult.status !in 100..599) {
            throw java.io.IOException("Cloak 请求返回无效状态码: ${fetchResult.status}")
        }
        val clean = io.legado.app.utils.Utf8BomUtils.removeUTF8BOM(fetchResult.body)
        val mediaType = fetchResult.contentType?.let { runCatching { it.toMediaType() }.getOrNull() }
        val httpCharset = mediaType?.charset()?.name()
        val selectedCharset = httpCharset ?: io.legado.app.utils.EncodingDetect.getHtmlEncode(clean)
        val resolvedCharset = runCatching { Charset.forName(selectedCharset) }.getOrDefault(Charsets.UTF_8)
        val decodedText = String(clean, resolvedCharset)
        val safeFinalUrl = fetchResult.url.toHttpUrlOrNull()?.toString() ?: browserReq.url
        val rawResponse = Response.Builder()
            .request(Request.Builder().url(safeFinalUrl).build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(fetchResult.status)
            .message(if (fetchResult.status in 200..299) "OK" else "HTTP ${fetchResult.status}")
            .apply { fetchResult.contentType?.takeIf { it.isNotBlank() }?.let { header("Content-Type", it) } }
            .body(fetchResult.body.toResponseBody(mediaType))
            .build()
        val strResp = StrResponse(rawResponse, decodedText).apply {
            encoding = io.legado.app.help.http.EncodingEvidence.inspect(
                fetchResult.body,
                decodedText,
                httpCharset,
                null,
                selectedCharset,
            )
        }
        io.legado.app.help.engine.Engine.siteAccounts?.checkResponse(url, strResp.raw)
        val isXml = strResp.raw.body.contentType()?.toString()
            ?.matches(AppPattern.xmlContentTypeRegex) == true
        return if (isXml && strResp.body?.trim()?.startsWith("<?xml", true) == false) {
            StrResponse(strResp.raw, "<?xml version=\"1.0\"?>" + strResp.body).apply { encoding = strResp.encoding }
        } else if (bodyJs != null) {
            val evaluated = evalJS(bodyJs!!, strResp.body).toString()
            StrResponse(strResp.raw, evaluated).apply { encoding = strResp.encoding }
        } else {
            strResp
        }
    }

    private suspend fun httpStrRequest(): StrResponse {
        applyChallengeUserAgent()
        return getClient().newCallStrResponse(retry) {
                     tag(SourceCookieScope::class.java, cookieScope)
                    addHeaders(headerMap)
                    when (method) {
                        RequestMethod.POST -> {
                            url(urlNoQuery)
                            val contentType = headerMap["Content-Type"]
                            val body = body
                            if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                                postForm(encodedForm ?: "")
                            } else if (!contentType.isNullOrBlank()) {
                                val requestBody = body.toRequestBody(contentType.toMediaType())
                                post(requestBody)
                            } else {
                                postJson(body)
                            }
                        }

                        RequestMethod.HEAD -> {
                            get(urlNoQuery, encodedQuery)
                            head()
                        }

                        else -> get(urlNoQuery, encodedQuery)
                    }
                }.let {
                io.legado.app.help.engine.Engine.siteAccounts?.checkResponse(url, it.raw)
                    val isXml = it.raw.body.contentType()?.toString()
                        ?.matches(AppPattern.xmlContentTypeRegex) == true
                    if (isXml && it.body?.trim()?.startsWith("<?xml", true) == false) {
                        StrResponse(it.raw, "<?xml version=\"1.0\"?>" + it.body).apply { encoding = it.encoding }
                    } else if (bodyJs != null) {
                        val body = evalJS(bodyJs!!, it.body).toString()
                        StrResponse(it.raw, body).apply { encoding = it.encoding }
                    } else it
                }
    }

    @JvmOverloads
    fun getStrResponse(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
    ): StrResponse {
        return runBlocking(coroutineContext) {
            getStrResponseAwait(jsStr, sourceRegex, useWebView)
        }
    }

    /**
     * 访问网站,返回Response
     */
    suspend fun getResponseAwait(onCall: (okhttp3.Call) -> Unit = {}): Response {
        concurrentRateLimiter.withLimit {
            setCookie()
            applyChallengeUserAgent()
            val response = getClient().newCallResponse(retry, onCall) {
                tag(SourceCookieScope::class.java, cookieScope)
                addHeaders(headerMap)
                when (method) {
                    RequestMethod.POST -> {
                        url(urlNoQuery)
                        val contentType = headerMap["Content-Type"]
                        val body = body
                        if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                            postForm(encodedForm ?: "")
                        } else if (!contentType.isNullOrBlank()) {
                            val requestBody = body.toRequestBody(contentType.toMediaType())
                            post(requestBody)
                        } else {
                            postJson(body)
                        }
                    }

                    else -> get(urlNoQuery, encodedQuery)
                }
            }
            return response
        }
    }

    internal suspend fun getHeadResponseAwait(): Response? {
        if (method != RequestMethod.GET) return null
        return concurrentRateLimiter.withLimit {
            setCookie()
            applyChallengeUserAgent()
            getClient().newCallResponse {
                tag(SourceCookieScope::class.java, cookieScope)
                addHeaders(headerMap)
                removeHeader("Range")
                get(urlNoQuery, encodedQuery)
                head()
            }
        }
    }

    internal suspend fun getRangePeekResponseAwait(maxBytes: Int = 511): Response? {
        if (method != RequestMethod.GET) return null
        return concurrentRateLimiter.withLimit {
            setCookie()
            applyChallengeUserAgent()
            getClient().newCallResponse {
                tag(SourceCookieScope::class.java, cookieScope)
                addHeaders(headerMap)
                removeHeader("Range")
                header("Range", "bytes=0-${maxBytes.coerceAtLeast(63)}")
                get(urlNoQuery, encodedQuery)
            }
        }
    }

    /**
     * 返回一个errResponse
     */
    fun getErrResponse(e: Throwable): Response = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(okhttp3.Protocol.HTTP_1_1)
        .code(500)
        .message(e.message ?: "Error Response")
        .body(e.stackTraceStr.toResponseBody(null))
        .build()

    /**
     * 返回一个errStrResponse
     */
    fun getErrStrResponse(e: Throwable): StrResponse =
        StrResponse(getErrResponse(e), e.stackTraceStr)

    private fun getClient(): OkHttpClient {
        validateDnsIpProxyCompatibility(proxy, dnsIp)
        // 服务端新增：规则没写 proxy 时按网站匹配管理员的代理（规则指定了 dnsIp 时保持直连）
        val adminProxy = if (proxy == null && dnsIp.isNullOrBlank()) {
            io.legado.web.security.ProxyResolver.resolve(source, url)
        } else null
        var client = getProxyClient(proxy ?: adminProxy?.toLegado())
        if (adminProxy != null) {
            // 管理员的代理只用于它列出的网站：跳转到其他网站时直连，不经过这个代理（按每次连接的主机选择）
            val fixed = client.proxy
            client = client.newBuilder().proxy(null).proxySelector(object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI): List<java.net.Proxy> =
                    listOf(if (fixed != null && adminProxy.allows(uri.toString())) fixed else java.net.Proxy.NO_PROXY)

                override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
            }).build()
        }
        if (
            readTimeoutMs == null &&
            callTimeoutMs == null &&
            followRedirects == null &&
            dnsIp == null
        ) {
            return client
        }
        val dnsAddresses = dnsIp?.let(::parseDnsIpAddresses)
        val targetHost = dnsAddresses?.let {
            urlNoQuery.toHttpUrlOrNull()?.host
                ?: throw IllegalArgumentException("dnsIp requires a valid HTTP URL")
        }
        val cronetInterceptor = if (
            urlTimeoutConfigured || followRedirects != null || dnsAddresses != null
        ) {
            null
        } else {
            null
        }
        return buildRequestClient(
            baseClient = client,
            readTimeoutMillis = readTimeoutMs,
            callTimeoutMillis = callTimeoutMs,
            followRedirects = followRedirects,
            targetHost = targetHost,
            dnsAddresses = dnsAddresses,
            interceptorToRemove = cronetInterceptor,
        )
    }

    private fun extractHostFromUrl(url: String): String? {
        return AppPattern.domainRegex.find(url)?.groupValues?.getOrNull(1)
    }


    fun getResponse(): Response {
        return runBlocking(coroutineContext) {
            getResponseAwait()
        }
    }

    private fun getByteArrayIfDataUri(): ByteArray? {
        if (!urlNoQuery.startsWith("data:")) {
            return null
        }
        val dataUriFindResult = AppPattern.dataUriRegex.find(urlNoQuery)
        if (dataUriFindResult != null) {
            val dataUriBase64 = dataUriFindResult.groupValues[1]
            val byteArray = Base64.decode(dataUriBase64, Base64.DEFAULT)
            return byteArray
        }
        return null
    }

    /**
     * 访问网站,返回ByteArray
     */
    suspend fun getByteArrayAwait(): ByteArray {
        getByteArrayIfDataUri()?.let {
            return it
        }
        return getResponseAwait().body.bytes()
    }

    fun getByteArray(): ByteArray {
        return runBlocking(coroutineContext) {
            getByteArrayAwait()
        }
    }

    /**
     * 访问网站,返回InputStream
     */
    suspend fun getInputStreamAwait(): InputStream {
        getByteArrayIfDataUri()?.let {
            return ByteArrayInputStream(it)
        }
        return getResponseAwait().body.byteStream()
    }

    fun getInputStream(): InputStream {
        return runBlocking(coroutineContext) {
            getInputStreamAwait()
        }
    }

    /**
     * 上传文件
     */
    suspend fun upload(fileName: String, file: Any, contentType: String): StrResponse {
        return getClient().newCallStrResponse(retry) {
            tag(SourceCookieScope::class.java, cookieScope)
            url(urlNoQuery)
            val bodyMap = GSON.fromJsonObject<HashMap<String, Any>>(body).getOrNull()!!
            bodyMap.forEach { entry ->
                if (entry.value.toString() == "fileRequest") {
                    bodyMap[entry.key] = mapOf(
                        Pair("fileName", fileName),
                        Pair("file", file),
                        Pair("contentType", contentType)
                    )
                }
            }
            postMultipart(type, bodyMap)
        }
    }

    private fun putHeaderCaseInsensitive(key: String, value: String) {
        headerMap.keys.removeIf { it.equals(key, ignoreCase = true) }
        headerMap[key] = value
    }

    private fun applyChallengeUserAgent() {
        io.legado.web.webview.ChallengeSolver.userAgentFor(url)?.let { ua ->
            putHeaderCaseInsensitive(UA_NAME, ua)
        }
    }

    /** 针对 HTTP 200/202 静态字面量 JS Cookie 拦截页做最多两轮零浏览器快通重试（兼容两段跳转与 Cloak 回退） */
    private suspend fun solveStaticJsCookieGate(initial: StrResponse, viaCloak: Boolean): StrResponse {
        var current = initial
        val attempted = hashSetOf<Pair<String, String>>()
        val activity = EngineContext.current?.onRequestActivity
        for (attempt in 0 until 2) {
            val staticCookies = io.legado.web.webview.ChallengeSolver.extractStaticJsChallengeCookies(current.raw, current.body)
                ?: break
            val targetUrl = current.url.ifBlank { url }
            val key = NetworkUtils.getSubDomain(targetUrl) to staticCookies
            if (!attempted.add(key)) break
            CookieStore.replaceCookie(targetUrl, staticCookies)
            refreshChallengeCookies(staticCookies)
            activity?.invoke(if (viaCloak) RequestActivity.browser else RequestActivity.http, null)
            current = if (viaCloak) cloakHttpStrRequest() else httpStrRequest()
            if (!io.legado.web.webview.ChallengeSolver.isChallenge(current.raw, current.body)) {
                break
            }
        }
        return current
    }

    /** 质询/拦截页通过后用新 Cookie 覆盖请求头中旧的同名 Cookie，避免重试继续带上过期值 */
    private fun refreshChallengeCookies(extraCookies: String? = null) {
        val existingCookie = headerMap.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
        val freshDbCookie = CookieStore.getCookie(domain)
        mergeCookies(existingCookie, freshDbCookie, extraCookies)
            ?.takeIf { it.isNotEmpty() }
            ?.let { putHeaderCaseInsensitive("Cookie", it) }
    }

    /**
     * 设置cookie 优先级
     * urlOption临时cookie > 数据库cookie
     */
    private fun setCookie() {
        val cookie = kotlin.run {
            /* 每次调用getXX cookieJar已经保存过了
            if (enabledCookieJar) {
                val key = "${domain}_cookieJar"
                CacheManager.getFromMemory(key)?.let {
                    return@run it
                }
            }
            */
            CookieStore.getCookie(domain)
        }
        val existingCookie = headerMap.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
        if (cookie.isNotEmpty()) {
            mergeCookies(cookie, existingCookie)?.let {
                putHeaderCaseInsensitive("Cookie", it)
            }
        }
        if (enabledCookieJar) {
            putHeaderCaseInsensitive(CookieManager.cookieJarHeader, "1")
        } else {
            headerMap.keys.removeIf { it.equals(CookieManager.cookieJarHeader, ignoreCase = true) }
        }
    }

    /**
     * 保存cookieJar中的cookie在访问结束时就保存,不等到下次访问
     */
    private fun saveCookie() {
        //书源启用保存cookie时 添加内存中的cookie到数据库
        if (enabledCookieJar) {
            val key = "${domain}_cookieJar"
            CacheManager.getFromMemory(key)?.let {
                if (it is String) {
                    CookieStore.replaceCookie(domain, it)
                    CacheManager.deleteMemory(key)
                }
            }
        }
    }


    fun getUserAgent(): String {
        return headerMap.get(UA_NAME, true) ?: AppConfig.userAgent
    }

    fun isPost(): Boolean {
        return method == RequestMethod.POST
    }

    /** 浏览器打开这个地址时发出的请求（网页版的远程浏览器自己发请求，与 getStrResponse 的请求方式相同） */
    data class BrowserRequest(val method: String, val url: String, val body: ByteArray?, val contentType: String?)

    fun browserRequest(): BrowserRequest {
        if (method != RequestMethod.POST) {
            val query = encodedQuery
            return BrowserRequest("GET", if (query.isNullOrEmpty()) urlNoQuery else "$urlNoQuery?$query", null, null)
        }
        val contentType = headerMap.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
        val body = body
        return when {
            // 表单已按书源的编码（如 GBK）做了 URL 编码，只含 ASCII
            !encodedForm.isNullOrEmpty() || body.isNullOrBlank() ->
                BrowserRequest("POST", urlNoQuery, (encodedForm ?: "").toByteArray(), "application/x-www-form-urlencoded")
            !contentType.isNullOrBlank() -> BrowserRequest("POST", urlNoQuery, body.toByteArray(), contentType)
            else -> BrowserRequest("POST", urlNoQuery, body.toByteArray(), "application/json; charset=utf-8")
        }
    }

    override fun getSource(): BaseSource? {
        return source
    }

    override fun getTag(): String? {
        return source?.getTag()
    }

    companion object {
        val paramPattern: Pattern = Pattern.compile("\\s*,\\s*(?=\\{)")

        internal fun decodeOptions(json: String, onLegacyFormat: () -> Unit = {}): UrlOption? =
            GSONStrict.fromJsonObject<UrlOption>(json).getOrNull()
                ?: GSON.fromJsonObject<UrlOption>(json).getOrNull()?.also { onLegacyFormat() }

        private val pagePattern = Pattern.compile("<(.*?)>")

        internal fun replacePageOptions(url: String, page: Int): String {
            var result = url
            val matcher = pagePattern.matcher(url)
            while (matcher.find()) {
                val pages = matcher.group(1)!!.split(",")
                val selected = if (page < pages.size) pages[page - 1] else pages.last()
                result = result.replace(matcher.group(), selected.trim { it <= ' ' })
            }
            return result
        }

        private val queryEncoder =
            RFC3986.UNRESERVED.orNew(PercentCodec.of("!$%&()*+,/:;=?@[\\]^`{|}"))

    }

    data class UrlOption(
        private var method: String? = null,
        private var charset: String? = null,
        private var headers: Any? = null,
        private var body: Any? = null,
        /**
         * 源Url
         **/
        private var origin: String? = null,
        /**
         * 重试次数
         **/
        private var retry: Int? = null,
        /**
         * 类型
         **/
        private var type: String? = null,
        /**
         * 是否使用webView
         **/
        private var webView: Any? = null,
        /**
         * webView中执行的js
         **/
        private var webJs: String? = null,
        /**
         * 读取超时（毫秒）
         **/
        private var timeout: Any? = null,
        /**
         * 是否跟随重定向
         **/
        private var followRedirects: Any? = null,
        /**
         * 自定义的域名ip
         **/
        @SerializedName(value = "dnsIp", alternate = ["resolveIp"])
        private var dnsIp: String? = null,
        /**
         * 解析完url参数时执行的js
         * 执行结果会赋值给url
         */
        private var js: String? = null,
        /**
         * 得到访问结果后执行的js,对结果进行二次处理
         * 执行结果返回为body
         */
        private var bodyJs: String? = null,
        /**
         * 服务器id
         */
        private var serverID: Long? = null,
        /**
         * webview等待页面加载完毕的延迟时间（毫秒）
         */
        private var webViewDelayTime: Long? = null,
    ) {
        fun setMethod(value: String?) {
            method = if (value.isNullOrBlank()) null else value
        }

        fun getMethod(): String? {
            return method
        }

        fun setCharset(value: String?) {
            charset = if (value.isNullOrBlank()) null else value
        }

        fun getCharset(): String? {
            return charset
        }

        fun setOrigin(value: String?) {
            origin = if (value.isNullOrBlank()) null else value
        }

        fun getOrigin(): String? {
            return origin
        }

        fun setRetry(value: String?) {
            retry = if (value.isNullOrEmpty()) null else value.toIntOrNull()
        }

        fun getRetry(): Int {
            return retry ?: 0
        }

        fun setType(value: String?) {
            type = if (value.isNullOrBlank()) null else value
        }

        fun getType(): String? {
            return type
        }

        fun useWebView(): Boolean {
            return when (webView) {
                null, "", false, "false" -> false
                else -> true
            }
        }

        fun useWebView(boolean: Boolean) {
            webView = if (boolean) true else null
        }

        fun setHeaders(value: String?) {
            headers = if (value.isNullOrBlank()) {
                null
            } else {
                GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
            }
        }

        fun getHeaderMap(): Map<*, *>? {
            return when (val value = headers) {
                is Map<*, *> -> value
                is String -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                else -> null
            }
        }

        fun setBody(value: String?) {
            body = when {
                value.isNullOrBlank() -> null
                value.isJsonObject() -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                value.isJsonArray() -> GSON.fromJsonArray<Map<String, Any>>(value).getOrNull()
                else -> value
            }
        }

        fun getBody(): String? {
            return body?.let {
                it as? String ?: GSON.toJson(it)
            }
        }

        fun setWebJs(value: String?) {
            webJs = if (value.isNullOrBlank()) null else value
        }

        fun getWebJs(): String? {
            return webJs
        }

        fun setTimeout(value: String?) {
            timeout = value
        }

        fun getTimeout(): Long? {
            return parseRequestTimeoutMillis(timeout)
        }

        fun setFollowRedirects(value: String?) {
            followRedirects = value
        }

        fun getFollowRedirects(): Boolean? {
            return parseBooleanOption(followRedirects)
        }

        fun setDnsIp(value: String?) {
            dnsIp = if (value.isNullOrBlank()) null else value.trim()
        }

        fun getDnsIp(): String? {
            return dnsIp
        }

        fun setJs(value: String?) {
            js = if (value.isNullOrBlank()) null else value
        }

        fun getJs(): String? {
            return js
        }

        fun setBodyJs(value: String?) {
            bodyJs = if (value.isNullOrBlank()) null else value
        }

        fun getBodyJs(): String? {
            return bodyJs
        }

        fun setServerID(value: String?) {
            serverID = if (value.isNullOrBlank()) null else value.toLong()
        }

        fun getServerID(): Long? {
            return serverID
        }

        fun setWebViewDelayTime(value: String?) {
            webViewDelayTime = if (value.isNullOrBlank()) null else value.toLong()
        }

        fun getWebViewDelayTime(): Long? {
            return webViewDelayTime
        }
    }

    data class ConcurrentRecord(
        /**
         * 开始访问时间
         */
        var time: Long,
        /**
         * 限制次数
         */
        var accessLimit : Int,
        /**
         * 间隔时间
         */
        var interval : Int,
        /**
         * 正在访问的个数
         */
        var frequency: Int
    )

}
