package io.legado.web.service

import com.google.gson.JsonParser
import io.legado.app.data.entities.RssSource
import io.legado.app.help.http.await
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import io.legado.web.security.ScriptUrls
import io.legado.web.webview.RssPlayerBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import org.jsoup.nodes.Document
import java.io.InterruptedIOException
import java.net.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit

enum class RssVideoHint { CONFIGURED, CANDIDATE }
data class RssVideoSelection(
    val url: String = "",
    val access: String? = null,
    val episode: Int = 1,
    val route: Int = 1,
    val season: Int = 1,
    val direct: Boolean = false,
)
data class RssVideoStream(
    val src: String,
    val episodes: Int,
    val hls: Boolean,
    val episodeLabels: List<String> = emptyList(),
    val routes: List<String> = emptyList(),
    val route: Int = 1,
    val seasons: List<String> = emptyList(),
    val season: Int = 1,
)
data class RssMediaSession(val version: Int, val expiresAt: Long)
internal data class RssMediaTicket(
    val userId: Long,
    val version: Int,
    val expiresAt: Long,
    val target: String,
    val proof: String,
    val cookieKey: String? = null,
)
internal data class EphemeralMediaCookies(val origin: HttpUrl, val cookies: List<Cookie>, val expiresAt: Long)

internal object RssVideo {
    const val MAX_EPISODES = 500
    const val MAX_CONTROLS = 50
    private const val PLAYLIST_TIMEOUT_MS = 30_000L
    private val playlistMagic = "#EXTM3U".encodeUtf8()
    private val utf8Bom = "\uFEFF".encodeUtf8()
    private val videoMarkup = Regex(
        "<video\\b|<source\\b|\\.m3u8\\b|\\.mp4\\b|\\bArtplayer\\b|\\bDPlayer\\b|\\bnew\\s+Hls\\b|createElement\\s*\\(\\s*['\"]video['\"]\\s*\\)",
        RegexOption.IGNORE_CASE,
    )
    private val scriptPlayerMarkup = Regex(
        "\\bnew\\s+(?:Hls|Artplayer|DPlayer)\\b|createElement\\s*\\(\\s*['\"]video['\"]\\s*\\)|\\.loadSource\\s*\\(",
        RegexOption.IGNORE_CASE,
    )

    fun hint(ruleVideo: String?, ruleContent: String?, jsLib: String?): RssVideoHint? = when {
        !ruleVideo.isNullOrBlank() -> RssVideoHint.CONFIGURED
        !ruleContent.isNullOrBlank() && (videoMarkup.containsMatchIn(ruleContent) ||
            jsLib?.let(videoMarkup::containsMatchIn) == true) -> RssVideoHint.CANDIDATE
        else -> null
    }

    fun hasScriptPlayer(raw: String?, doc: Document?, enableJs: Boolean): Boolean {
        if (!enableJs || raw.isNullOrBlank() || doc == null) return false
        val hasInlineScript = doc.selectFirst("script:not([src])") != null
        if (doc.selectFirst("video") != null) return hasInlineScript
        return hasInlineScript && scriptPlayerMarkup.containsMatchIn(raw)
    }

    fun articleHint(ruleVideo: String?, raw: String?, doc: Document?, enableJs: Boolean = false) = when {
        !ruleVideo.isNullOrBlank() -> RssVideoHint.CONFIGURED
        doc?.selectFirst("video") != null -> RssVideoHint.CANDIDATE
        hasScriptPlayer(raw, doc, enableJs) -> RssVideoHint.CANDIDATE
        else -> null
    }

    /**
     * 构造订阅媒体拉取用的安全非凭据请求头：优先复用订阅源静态 JSON header 中的 User-Agent（缺省用移动端浏览器 UA）
     * 与明确配置的 Referer（不执行 JS、不跨源转发 Cookie / Authorization），避免媒体 CDN 因裸 OkHttp UA 返回 403/444。
     */
    fun safeMediaHeaders(source: RssSource): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val raw = source.header?.trim().orEmpty()
        if (raw.startsWith("{") && !ScriptUrls.hasScript(raw)) {
            runCatching {
                val obj = JsonParser.parseString(raw).asJsonObject
                for ((k, v) in obj.entrySet()) {
                    if (!v.isJsonPrimitive) continue
                    val value = v.asString.trim()
                    if (value.isEmpty() || value.contains('\r') || value.contains('\n')) continue
                    when {
                        k.equals("User-Agent", ignoreCase = true) -> out["User-Agent"] = value
                        k.equals("Referer", ignoreCase = true) -> {
                            value.toHttpUrlOrNull()?.takeIf(::validTarget)?.let { out["Referer"] = it.toString() }
                        }
                    }
                }
            }
        }
        out.putIfAbsent("User-Agent", RssPlayerBrowser.DEFAULT_PLAYER_UA)
        out["Accept"] = "*/*"
        return out
    }

    private fun Request.Builder.applyMediaHeaders(headers: Map<String, String>): Request.Builder {
        val effective = if (headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) headers
        else headers + ("User-Agent" to RssPlayerBrowser.DEFAULT_PLAYER_UA)
        for ((k, v) in effective) header(k, v)
        return this
    }

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .socketFactory(NetworkGuard.socketFactory)
        .followSslRedirects(false)
        .connectTimeout(Duration.ofSeconds(8))
        .readTimeout(Duration.ofSeconds(15))
        .build()

    fun targets(rule: AnalyzeRule, selector: String, pageUrl: String): List<HttpUrl> {
        val base = pageUrl.toHttpUrlOrNull() ?: return emptyList()
        return rule.getStringList(selector).orEmpty().asSequence()
            .mapNotNull { raw -> mediaTarget(base, raw) }
            .filter(::isPlayable)
            .distinct().take(MAX_EPISODES).toList()
    }

    fun embeddedTargets(doc: Document, pageUrl: String): List<HttpUrl> {
        val base = pageUrl.toHttpUrlOrNull() ?: return emptyList()
        return doc.select("video").asSequence().mapNotNull { video ->
            sequenceOf(video.attr("src")).plus(video.select("source[src]").asSequence().map { it.attr("src") })
                .mapNotNull { mediaTarget(base, it) }.firstOrNull(::isPlayable)
        }.distinct().take(MAX_EPISODES).toList()
    }

    fun isHls(url: HttpUrl) = url.encodedPath.endsWith(".m3u8", true) || url.encodedPath.endsWith(".m3u", true)

    private fun isMp4(url: HttpUrl) = url.encodedPath.endsWith(".mp4", true)

    internal fun looksLikeHlsUrl(url: HttpUrl): Boolean =
        isHls(url) || url.toString().contains(".m3u8", ignoreCase = true) ||
            Regex("""/(?:m3u8|hls)(?:/|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url.encodedPath)

    private fun isPlayable(url: HttpUrl) = isHls(url) || isMp4(url) || looksLikeHlsUrl(url)

    /** 旧版订阅播放器已由隔离浏览器显式从 Hls.loadSource / video[src] 捕获，允许无后缀或查询参数型动态流地址。 */
    fun legacyTarget(base: HttpUrl, raw: String) = mediaTarget(base, raw)

    private fun clientFor(ephemeralCookies: EphemeralMediaCookies?): OkHttpClient {
        if (ephemeralCookies == null || ephemeralCookies.cookies.isEmpty()) return client
        val origin = ephemeralCookies.origin
        val cookies = ephemeralCookies.cookies
        return client.newBuilder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
                    url.username.isNotEmpty() || url.password.isNotEmpty()
                ) return emptyList()
                val now = System.currentTimeMillis()
                return cookies.filter { it.expiresAt > now && it.matches(url) }
            }
        }).build()
    }

    suspend fun playbackIsHls(
        url: HttpUrl,
        direct: Boolean,
        hintedHls: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        ephemeralCookies: EphemeralMediaCookies? = null,
    ): Boolean {
        val activeClient = clientFor(ephemeralCookies)
        if (isMp4(url)) return false
        if (isHls(url)) {
            return direct || !checkMp4Redirect {
                activeClient.newCall(Request.Builder().url(url).applyMediaHeaders(headers).head().build()).await().use { it.confirmsMp4Redirect() }
            }
        }
        val fallback = hintedHls || looksLikeHlsUrl(url)
        if (direct) return fallback
        return checkMediaHead(fallback) {
            val headDecision: Boolean? = runCatching {
                activeClient.newCall(Request.Builder().url(url).applyMediaHeaders(headers).head().build()).await().use { response ->
                    when {
                        !response.isSuccessful -> null
                        response.isHlsPlaylist() -> true
                        response.confirmsDirectMediaRedirect() || response.hasDirectMediaType() || isMp4(response.request.url) -> false
                        else -> null
                    }
                }
            }.getOrNull()
            if (headDecision != null) return@checkMediaHead headDecision
            // HEAD 不可用（如 405）或返回模糊类型时，做 512 字节前导嗅探确认是否为 #EXTM3U。
            activeClient.newCall(Request.Builder().url(url).applyMediaHeaders(headers).header("Range", "bytes=0-511").build()).await().use { response ->
                when {
                    !response.isSuccessful -> fallback
                    response.isHlsPlaylist() || response.peekIsHlsPlaylist() -> true
                    response.hasDirectMediaType() || isMp4(response.request.url) -> false
                    else -> fallback
                }
            }
        }
    }

    suspend fun open(
        url: HttpUrl,
        range: String?,
        headers: Map<String, String> = emptyMap(),
        ephemeralCookies: EphemeralMediaCookies? = null,
        proxy: (HttpUrl) -> String,
    ): AudioService.Upstream {
        val activeClient = clientFor(ephemeralCookies)
        val request = Request.Builder().url(url).applyMediaHeaders(headers)
            .apply { if (range != null) header("Range", range) }.build()
        val call = activeClient.newCall(request)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PLAYLIST_TIMEOUT_MS)
        var pending: Response? = null
        try {
            val response = if (isMp4(url)) {
                call.await().also { pending = it }
            } else {
                withTimeoutOrNull(PLAYLIST_TIMEOUT_MS) { call.await().also { pending = it } }
                    ?: throw InterruptedIOException("timeout")
            }
            if (!response.isSuccessful && response.code != 416) {
                throw BadRequestException("加载订阅视频失败: HTTP ${response.code}")
            }
            val source = response.body.source()
            val mediaType = response.body.contentType()?.type
            val ambiguousRedirect = response.isSuccessful && isHls(url) && response.request.url != url &&
                !isMp4(response.request.url) && mediaType != "audio" && mediaType != "video"
            val playlist = response.isHlsPlaylist() || withContext(Dispatchers.IO) {
                if (response.peekIsHlsPlaylist()) true
                else if (ambiguousRedirect) {
                    source.timeout().deadlineNanoTime(deadline)
                    val offset = if (source.rangeEquals(0, utf8Bom)) utf8Bom.size.toLong() else 0L
                    source.rangeEquals(offset, playlistMagic)
                } else false
            }
            // Apply the total deadline to playlists. Streamed media uses the socket read timeout.
            if (!playlist) {
                if (ambiguousRedirect) source.timeout().clearDeadline()
                if (shouldStripDisguisedTsHeader(true, range, response.code, response.header("Content-Range"))) {
                    val headBytes = withContext(Dispatchers.IO) { response.peekLeadingBytes(MAX_DISGUISED_TS_PEEK) }
                    val ct = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
                    val skip = findDisguisedTsOffset(headBytes, headBytes.size, ct)
                    if (skip > 0) {
                        return AudioService.Upstream.Media(
                            response = response,
                            skipLeadingBytes = skip,
                            overrideContentType = "video/mp2t",
                        ).also { pending = null }
                    }
                }
                return AudioService.Upstream.Media(response).also { pending = null }
            }
            val text = withContext(Dispatchers.IO) {
                source.timeout().deadlineNanoTime(deadline)
                val bytes = source.inputStream().readNBytes(MAX_PLAYLIST_BYTES + 1)
                if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
                bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            }
            if (text.lineSequence().firstOrNull()?.trim()?.equals("#EXTM3U", ignoreCase = true) != true) {
                throw BadRequestException("播放列表格式无效")
            }
            return AudioService.Upstream.Playlist(rewriteHlsPlaylist(text) { raw ->
                val target = mediaTarget(response.request.url, raw)
                    ?: throw BadRequestException("播放列表包含不支持的地址")
                proxy(target)
            })
        } finally {
            pending?.close()
        }
    }

    fun validTarget(url: HttpUrl) = url.isHttps && url.username.isEmpty() && url.password.isEmpty()

    private fun mediaTarget(base: HttpUrl, raw: String): HttpUrl? = raw.trim()
        .takeIf { it.length in 1..4096 && !it.contains(",{") && !ScriptUrls.hasScript(it) }
        ?.let(base::resolve)?.takeIf(::validTarget)?.newBuilder()?.fragment(null)?.build()
}
