package io.legado.web.service

import io.legado.app.help.http.await
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import java.net.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit

enum class RssVideoHint { CONFIGURED, CANDIDATE }
data class RssVideoSelection(
    val url: String = "", val access: String? = null, val episode: Int = 1, val direct: Boolean = false,
    val mediaTicket: Boolean = false,
)
data class RssVideoStream(val src: String, val episodes: Int, val hls: Boolean)
data class RssMediaSession(val version: Int, val expiresAt: Long)
internal data class RssMediaTicket(val userId: Long, val version: Int, val expiresAt: Long, val target: String, val proof: String)

internal object RssVideo {
    const val MAX_EPISODES = 500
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
        .callTimeout(Duration.ofSeconds(30))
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

    suspend fun open(url: HttpUrl, range: String?, proxy: (HttpUrl) -> String): AudioService.Upstream {
        val request = Request.Builder().url(url).apply { if (range != null) header("Range", range) }.build()
        val call = client.newCall(request)
        // A full MP4 can outlive the playlist deadline; the socket read timeout still bounds stalls.
        if (isMp4(url)) call.timeout().timeout(0, TimeUnit.SECONDS)
        val response = call.await()
        if (!response.isSuccessful && response.code != 416) {
            response.close()
            throw BadRequestException("加载订阅视频失败: HTTP ${response.code}")
        }
        val finalUrl = response.request.url
        if (!response.isSuccessful || !(isHls(url) || isHls(finalUrl) ||
                response.header("Content-Type").orEmpty().contains("mpegurl", true))) {
            return AudioService.Upstream.Media(response)
        }
        val text = response.use {
            withContext(Dispatchers.IO) {
                val bytes = it.body.byteStream().readNBytes(MAX_PLAYLIST_BYTES + 1)
                if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
                bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            }
        }
        if (text.lineSequence().firstOrNull()?.trim() != "#EXTM3U") throw BadRequestException("播放列表格式无效")
        return AudioService.Upstream.Playlist(rewriteHlsPlaylist(text) { raw ->
            val target = mediaTarget(finalUrl, raw)
                ?: throw BadRequestException("播放列表包含不支持的地址")
            proxy(target)
        })
    }

    fun validTarget(url: HttpUrl) = url.isHttps && url.username.isEmpty() && url.password.isEmpty()

    private fun mediaTarget(base: HttpUrl, raw: String): HttpUrl? = raw.trim()
        .takeIf { it.length in 1..4096 && !it.contains(",{") && !io.legado.web.security.ScriptUrls.hasScript(it) }
        ?.let(base::resolve)?.takeIf(::validTarget)?.newBuilder()?.fragment(null)?.build()
}
