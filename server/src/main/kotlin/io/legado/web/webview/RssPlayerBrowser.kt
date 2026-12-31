package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.help.http.await
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class RssPlayerBrowser(private val headless: () -> CdpWebViewProvider?) {
    internal data class Page(
        val article: HttpUrl,
        val html: String,
        val useOrigin: Boolean,
        val preload: String?,
        val inject: String?,
        val userAgent: String?,
    )

    internal data class Playback(
        val url: String,
        val episodes: Int,
        val hlsHint: Boolean = false,
        val episodeLabels: List<String> = emptyList(),
        val routes: List<String> = emptyList(),
        val route: Int = 1,
        val seasons: List<String> = emptyList(),
        val season: Int = 1,
        val message: String? = null,
        val cookies: List<Cookie> = emptyList(),
        val cookieOrigin: HttpUrl? = null,
    )

    private val script = checkNotNull(javaClass.getResource("/scripts/rss-player.js")).readText()
    private val baseClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(NetworkGuard.socketFactory)
        .followRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()

    suspend fun resolve(page: Page, episode: Int, route: Int = 1, season: Int = 1): Playback? {
        if (page.html.length > MAX_REPLY) return null
        val browser = headless() ?: throw BadRequestException("未配置默认浏览器，无法解析旧版订阅视频")
        // 即使源配置了 loadWithBaseUrl=false，仍以文章同源地址作为离线沙箱文档地址，
        // 以便页面内同源 ajaxAwait / fetch 拉取选集和播放凭证；所有出站请求仍由 Fetch 拦截严格限定为同源。
        val origin = page.article
        val address = origin.newBuilder().fragment(null).build().toString()
        return try {
            withTimeoutOrNull(20_000) {
                browser.withRssPlaybackPage { conn, session, frame ->
                    resolvePage(page, episode, route, season, conn, session, frame, address, origin) { js ->
                        browser.evaluate(conn, session, js)
                    }
                }
            }
        } catch (_: IOException) {
            throw BadRequestException("无法连接旧版订阅视频解析浏览器")
        }
    }

    private suspend fun resolvePage(
        page: Page,
        episode: Int,
        route: Int,
        season: Int,
        conn: CdpWebViewProvider.CdpConnection,
        session: String,
        frame: String,
        address: String,
        origin: HttpUrl,
        evaluate: suspend (String) -> String?,
    ): Playback? = coroutineScope {
        val loaded = CompletableDeferred<Unit>()
        val served = AtomicBoolean()
        val remaining = AtomicInteger(20)
        // 单次解析专用的内存 CookieJar：仅保留本次同源会话（如临时访客 bootstrap 凭据），解析结束立即丢弃，不跨用户或跨源复用。
        val cookieJar = EphemeralSameOriginCookieJar(origin)
        val pageClient = baseClient.newBuilder().cookieJar(cookieJar).build()
        val listener: (String, JsonObject) -> Unit = { method, event ->
            when (method) {
                "Page.domContentEventFired" -> if (served.get()) loaded.complete(Unit)
                "Fetch.requestPaused" -> launch {
                    val id = event["requestId"].asString
                    val req = event.getAsJsonObject("request")
                    val url = req["url"].asString
                    val type = event["resourceType"].asString
                    val mainFrame = event["frameId"]?.asString == frame
                    when {
                        type == "Document" && mainFrame && url == address && served.compareAndSet(false, true) ->
                            conn.send("Fetch.fulfillRequest", response(id, 200, "text/html; charset=utf-8", page.html.toByteArray(), sandbox = true), session)
                        type == "Script" && mainFrame && served.get() && isShimmedPlayerScript(url) ->
                            conn.send("Fetch.fulfillRequest", response(id, 200, "application/javascript; charset=utf-8", SHIMMED_SCRIPT_BODY), session)
                        (type == "Fetch" || type == "XHR") && mainFrame && served.get() &&
                            url.toHttpUrlOrNull()?.sameOrigin(origin) == true && remaining.getAndDecrement() > 0 -> {
                            val body = relay(pageClient, req, url, address, origin, page.userAgent)
                            conn.send("Fetch.fulfillRequest", response(id, body.status, body.type, body.bytes), session)
                        }
                        else -> conn.send("Fetch.failRequest", JsonObject().apply {
                            addProperty("requestId", id)
                            addProperty("errorReason", "BlockedByClient")
                        }, session)
                    }
                }
            }
        }
        conn.addListener(session, listener)
        try {
            val product = conn.send("Browser.getVersion")["product"]?.asString.orEmpty()
            val major = CHROMIUM_VERSION.find(product)?.groupValues?.get(1)?.toIntOrNull()
            if (major == null || major < 152) throw BadRequestException("旧版订阅视频解析需要 Chromium 152 或更新版本")
            conn.send("Page.enable", sessionId = session)
            conn.send("Fetch.enable", JsonObject().apply {
                add("patterns", JsonArray().apply { add(JsonObject().apply { addProperty("urlPattern", "*") }) })
            }, session)
            // The offline target still accepts intercepted fulfillments, but must never just continue a request.
            conn.send("Network.emulateNetworkConditions", JsonObject().apply {
                addProperty("offline", true)
                addProperty("latency", 0)
                addProperty("downloadThroughput", 0)
                addProperty("uploadThroughput", 0)
            }, session)
            conn.send("Page.addScriptToEvaluateOnNewDocument", JsonObject().apply {
                addProperty(
                    "source",
                    script + "\n;((java, source, cache) => {\n${page.preload.orEmpty()}\n})(window.__rssBridge, window.__rssSource, window.__rssCache);",
                )
            }, session)
            conn.send("Page.navigate", JsonObject().apply { addProperty("url", address) }, session)
            loaded.await()
            page.inject?.takeIf(String::isNotBlank)?.let { evaluate(it) }
            val result = evaluate("window.__rssResolve($episode, $route, $season)") ?: return@coroutineScope null
            val parsed = parseResolveResult(result) ?: return@coroutineScope null
            val capturedCookies = cookieJar.snapshot()
            if (capturedCookies.isEmpty()) parsed else parsed.copy(cookies = capturedCookies, cookieOrigin = origin)
        } finally {
            conn.removeListener(session, listener)
        }
    }

    private data class Reply(val status: Int, val type: String = "text/plain", val bytes: ByteArray = byteArrayOf())

    private suspend fun relay(
        client: OkHttpClient,
        req: JsonObject,
        url: String,
        referer: String,
        origin: HttpUrl,
        userAgent: String?,
    ): Reply {
        val headers = req.getAsJsonObject("headers")
        fun header(name: String) = headers.entrySet().firstOrNull { it.key.equals(name, true) }?.value?.asString
        val contentType = header("Content-Type")?.toMediaTypeOrNull()
        val method = req["method"].asString
        if (method != "GET" && method != "POST") return Reply(405)
        val payload = req["postData"]?.asString.orEmpty().toByteArray()
        if (payload.size > 64 * 1024) return Reply(413)
        val effectiveUa = userAgent?.takeIf(String::isNotBlank) ?: DEFAULT_PLAYER_UA
        val originHeader = buildString {
            append(origin.scheme).append("://").append(origin.host)
            if (origin.port != HttpUrl.defaultPort(origin.scheme)) append(':').append(origin.port)
        }
        val request = Request.Builder().url(url)
            .method(method, if (method == "POST") payload.toRequestBody(contentType) else null)
            .header("Accept", "application/json, text/html, text/plain, */*")
            .header("User-Agent", effectiveUa)
            .header("Referer", referer)
            .apply { if (method == "POST") header("Origin", originHeader) }
            .build()
        return try {
            client.newCall(request).await().use { res ->
                if (res.code in 300..399) return Reply(502)
                if (!res.isSuccessful) return Reply(res.code)
                val type = res.body.contentType()?.let { "${it.type}/${it.subtype}" } ?: "text/plain"
                if (type !in setOf("application/json", "application/octet-stream", "text/plain", "text/html")) return Reply(415)
                val bytes = withContext(Dispatchers.IO) { res.body.byteStream().readNBytes(MAX_REPLY + 1) }
                if (bytes.size > MAX_REPLY) Reply(413) else Reply(200, type, bytes)
            }
        } catch (_: IOException) {
            Reply(502)
        }
    }

    private class EphemeralSameOriginCookieJar(private val origin: HttpUrl) : CookieJar {
        private val store = ConcurrentHashMap<String, Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (!url.sameOrigin(origin)) return
            val now = System.currentTimeMillis()
            for (cookie in cookies) {
                if (cookie.expiresAt <= now) store.remove(cookie.name) else store[cookie.name] = cookie
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (!url.sameOrigin(origin)) return emptyList()
            val now = System.currentTimeMillis()
            return store.values.filter { it.expiresAt > now && it.matches(url) }
        }

        fun snapshot(): List<Cookie> {
            val now = System.currentTimeMillis()
            return store.values.filter { it.expiresAt > now }
        }
    }

    private fun response(id: String, status: Int, type: String, bytes: ByteArray, sandbox: Boolean = false) = JsonObject().apply {
        addProperty("requestId", id)
        addProperty("responseCode", status)
        add("responseHeaders", JsonArray().apply {
            fun header(name: String, value: String) = add(JsonObject().apply { addProperty("name", name); addProperty("value", value) })
            header("Content-Type", type)
            header("Cache-Control", "no-store")
            if (sandbox) {
                header("Content-Security-Policy", "sandbox allow-same-origin allow-scripts; default-src 'none'; script-src 'unsafe-inline'; connect-src 'self'; form-action 'none'; base-uri 'none'")
                header("Connection-Allowlist", "(response-origin); redirects=block; webrtc=block")
                header("X-DNS-Prefetch-Control", "off")
            }
        })
        addProperty("body", Base64.getEncoder().encodeToString(bytes))
    }

    companion object {
        private const val MAX_REPLY = 1024 * 1024
        private const val MAX_RESOLVE_JSON = 64 * 1024
        private const val MAX_EPISODES = 500
        private const val MAX_CONTROLS = 50
        private val SHIMMED_SCRIPT_BODY = "/* shimmed */".toByteArray()
        private val CHROMIUM_VERSION = Regex("^(?:HeadlessChrome|Chrome|Chromium)/(\\d+)\\.")
        private val SHIMMED_PLAYER_SCRIPT = Regex(
            "(?:^|/)(?:hls|artplayer|dplayer|flv|mpegts)(?:[.-][^/]*)?\\.js$",
            RegexOption.IGNORE_CASE,
        )
        internal const val DEFAULT_PLAYER_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private fun HttpUrl.sameOrigin(other: HttpUrl) =
            scheme == other.scheme && host == other.host && port == other.port &&
                username.isEmpty() && password.isEmpty()

        internal fun isShimmedPlayerScript(rawUrl: String): Boolean {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return false
            if (parsed.scheme != "https" && parsed.scheme != "http") return false
            return SHIMMED_PLAYER_SCRIPT.containsMatchIn(parsed.encodedPath)
        }

        internal fun parseResolveResult(raw: String): Playback? {
            if (raw.isBlank() || raw.length > MAX_RESOLVE_JSON) return null
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) {
                val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return null
                val episodes = obj["episodes"]?.takeIf { it.isJsonPrimitive }?.asInt?.takeIf { it in 1..MAX_EPISODES }
                    ?: return null
                val url = obj["url"]?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val hlsHint = obj["hls"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true
                fun labelList(key: String, max: Int): List<String> =
                    obj[key]?.takeIf { it.isJsonArray }?.asJsonArray?.asSequence()
                        ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty)?.take(48) }
                        ?.take(max)?.toList().orEmpty()
                val episodeLabels = labelList("episodeLabels", episodes)
                val routes = labelList("routes", MAX_CONTROLS)
                val seasons = labelList("seasons", MAX_CONTROLS)
                val route = obj["route"]?.takeIf { it.isJsonPrimitive }?.asInt?.coerceIn(1, routes.size.coerceAtLeast(1)) ?: 1
                val season = obj["season"]?.takeIf { it.isJsonPrimitive }?.asInt?.coerceIn(1, seasons.size.coerceAtLeast(1)) ?: 1
                val message = obj["message"]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty)?.take(120)
                return Playback(
                    url = url,
                    episodes = episodes,
                    hlsHint = hlsHint,
                    episodeLabels = episodeLabels,
                    routes = routes,
                    route = route,
                    seasons = seasons,
                    season = season,
                    message = message,
                )
            }
            // 兼容旧版多行纯文本协议
            val split = raw.indexOf('\n')
            if (split < 0 || raw.length > 4120) return null
            val count = raw.substring(0, split).toIntOrNull()?.takeIf { it in 1..MAX_EPISODES } ?: return null
            val rest = raw.substring(split + 1)
            val second = rest.indexOf('\n')
            return if (second >= 0) {
                val hint = rest.substring(0, second).trim()
                val url = rest.substring(second + 1).trim()
                Playback(url, count, hlsHint = hint.equals("hls", ignoreCase = true))
            } else {
                Playback(rest.trim(), count, hlsHint = false)
            }
        }
    }
}
