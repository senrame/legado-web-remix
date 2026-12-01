package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.http.await
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class RssPlayerBrowser(private val headless: () -> CdpWebViewProvider?) {
    internal data class Page(
        val article: HttpUrl, val html: String, val useOrigin: Boolean, val preload: String?, val inject: String?, val userAgent: String?,
    )
    internal data class Playback(val url: String, val episodes: Int)

    private val script = checkNotNull(javaClass.getResource("/scripts/rss-player.js")).readText()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(NetworkGuard.socketFactory)
        .followRedirects(false).callTimeout(6, TimeUnit.SECONDS).build()

    suspend fun resolve(page: Page, episode: Int): Playback? {
        if (page.html.length > MAX_REPLY) return null
        val browser = headless() ?: throw BadRequestException("未配置默认浏览器，无法解析旧版订阅视频")
        val origin = page.article.takeIf { page.useOrigin }
        val address = (origin?.newBuilder()?.fragment(null)?.build()?.toString() ?: "https://rss-player.invalid/")
        val request = WebViewProvider.Request(address, null, null, null,
            proxyServer = "http://127.0.0.1:9")
        return try {
            withTimeoutOrNull(14_000) {
                browser.withPage(request) { conn, session, frame ->
                    resolvePage(page, episode, conn, session, frame, address, origin) { js -> browser.evaluate(conn, session, js) }
                }
            }
        } catch (_: IOException) {
            throw BadRequestException("无法连接旧版订阅视频解析浏览器")
        }
    }

    private suspend fun resolvePage(
        page: Page, episode: Int, conn: CdpWebViewProvider.CdpConnection, session: String, frame: String,
        address: String, origin: HttpUrl?, evaluate: suspend (String) -> String?,
    ): Playback? = coroutineScope {
        val loaded = CompletableDeferred<Unit>()
        val served = AtomicBoolean()
        val remaining = AtomicInteger(12)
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
                        (type == "Fetch" || type == "XHR") && mainFrame && served.get() && origin != null &&
                            url.toHttpUrlOrNull()?.sameOrigin(origin) == true && remaining.getAndDecrement() > 0 -> {
                            val body = relay(req, url, page.userAgent)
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
                addProperty("source", script + "\n;((java, source) => {\n${page.preload.orEmpty()}\n})(window.__rssBridge, undefined);")
            }, session)
            conn.send("Page.navigate", JsonObject().apply { addProperty("url", address) }, session)
            loaded.await()
            page.inject?.takeIf(String::isNotBlank)?.let { evaluate(it) }
            val result = evaluate("window.__rssResolve($episode)") ?: return@coroutineScope null
            val split = result.indexOf('\n')
            if (split < 0 || result.length > 4112) return@coroutineScope null
            val count = result.substring(0, split).toIntOrNull()?.takeIf { it in 1..500 } ?: return@coroutineScope null
            Playback(result.substring(split + 1), count)
        } finally {
            conn.removeListener(session, listener)
        }
    }

    private data class Reply(val status: Int, val type: String = "text/plain", val bytes: ByteArray = byteArrayOf())

    private suspend fun relay(req: JsonObject, url: String, userAgent: String?): Reply {
        val headers = req.getAsJsonObject("headers")
        fun header(name: String) = headers.entrySet().firstOrNull { it.key.equals(name, true) }?.value?.asString
        val contentType = header("Content-Type")?.toMediaTypeOrNull()
        val method = req["method"].asString
        if (method != "GET" && method != "POST") return Reply(405)
        val payload = req["postData"]?.asString.orEmpty().toByteArray()
        if (payload.size > 64 * 1024) return Reply(413)
        val request = Request.Builder().url(url)
            .method(method, if (method == "POST") payload.toRequestBody(contentType) else null)
            .header("Accept", "application/json, text/html, text/plain, */*")
            .apply { if (userAgent != null) header("User-Agent", userAgent) }.build()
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

    private fun HttpUrl.sameOrigin(other: HttpUrl) = scheme == other.scheme && host == other.host && port == other.port &&
        username.isEmpty() && password.isEmpty()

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
        private val CHROMIUM_VERSION = Regex("^(?:HeadlessChrome|Chrome|Chromium)/(\\d+)\\.")
    }
}
