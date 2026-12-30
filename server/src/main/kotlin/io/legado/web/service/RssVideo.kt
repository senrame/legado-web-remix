package io.legado.web.service

import io.legado.app.help.http.await
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    val url: String = "", val access: String? = null, val episode: Int = 1, val direct: Boolean = false,
)
data class RssVideoStream(val src: String, val episodes: Int, val hls: Boolean)
data class RssMediaSession(val version: Int, val expiresAt: Long)
internal data class RssMediaTicket(val userId: Long, val version: Int, val expiresAt: Long, val target: String, val proof: String)

internal object RssVideo {
    const val MAX_EPISODES = 500
    private const val PLAYLIST_TIMEOUT_MS = 30_000L
    private val playlistMagic = "#EXTM3U".encodeUtf8()
    private val utf8Bom = "\uFEFF".encodeUtf8()
    private val videoMarkup = Regex("<video\\b|<source\\b|\\.m3u8\\b|\\.mp4\\b", RegexOption.IGNORE_CASE)

    fun hint(ruleVideo: String?, ruleContent: String?, jsLib: String?): RssVideoHint? = when {
        !ruleVideo.isNullOrBlank() -> RssVideoHint.CONFIGURED
        !ruleContent.isNullOrBlank() && (videoMarkup.containsMatchIn(ruleContent) ||
            jsLib?.let(videoMarkup::containsMatchIn) == true) -> RssVideoHint.CANDIDATE
        else -> null
    }

    fun articleHint(ruleVideo: String?, doc: Document?) = when {
        !ruleVideo.isNullOrBlank() -> RssVideoHint.CONFIGURED
        doc?.selectFirst("video") != null -> RssVideoHint.CANDIDATE
        else -> null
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

    fun isHls(url: HttpUrl) = url.encodedPath.endsWith(".m3u8", true)

    private fun isMp4(url: HttpUrl) = url.encodedPath.endsWith(".mp4", true)

    private fun isPlayable(url: HttpUrl) = isHls(url) || isMp4(url)

    fun legacyTarget(base: HttpUrl, raw: String) = mediaTarget(base, raw)?.takeIf(::isPlayable)

    suspend fun playbackIsHls(url: HttpUrl, direct: Boolean): Boolean = isHls(url) &&
        (direct || !checkMp4Redirect {
            client.newCall(Request.Builder().url(url).head().build()).await().use { it.confirmsMp4Redirect() }
        })

    suspend fun open(url: HttpUrl, range: String?, proxy: (HttpUrl) -> String): AudioService.Upstream {
        val request = Request.Builder().url(url).apply { if (range != null) header("Range", range) }.build()
        val call = client.newCall(request)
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
            // A playlist URL can redirect to a generic endpoint that omits its MIME type.
            val ambiguousRedirect = response.isSuccessful && isHls(url) && response.request.url != url &&
                !isMp4(response.request.url) && mediaType != "audio" && mediaType != "video"
            val playlist = response.isHlsPlaylist() || (ambiguousRedirect && withContext(Dispatchers.IO) {
                source.timeout().deadlineNanoTime(deadline)
                val offset = if (source.rangeEquals(0, utf8Bom)) utf8Bom.size.toLong() else 0L
                source.rangeEquals(offset, playlistMagic)
            })
            // Apply the total deadline to playlists. Streamed media uses the socket read timeout.
            if (!playlist) {
                if (ambiguousRedirect) source.timeout().clearDeadline()
                return AudioService.Upstream.Media(response).also { pending = null }
            }
            val text = withContext(Dispatchers.IO) {
                source.timeout().deadlineNanoTime(deadline)
                val bytes = source.inputStream().readNBytes(MAX_PLAYLIST_BYTES + 1)
                if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
                bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            }
            if (text.lineSequence().firstOrNull()?.trim() != "#EXTM3U") throw BadRequestException("播放列表格式无效")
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
        .takeIf { it.length in 1..4096 && !it.contains(",{") && !io.legado.web.security.ScriptUrls.hasScript(it) }
        ?.let(base::resolve)?.takeIf(::validTarget)?.newBuilder()?.fragment(null)?.build()
}
