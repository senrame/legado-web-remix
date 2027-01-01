package io.legado.web.service

import io.legado.app.constant.BookType
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.http.CookieManager
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.NetworkUtils

import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.engine.runEngine
import io.legado.web.routes.compactGson
import io.legado.web.security.ScriptUrls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okio.Buffer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.Base64
import kotlin.coroutines.coroutineContext

/**
 * 音频书源的播放：正文是音频地址（可带 `,{"headers":…}` 参数），由服务器带上书源的请求头、Cookie 转发，
 * 支持 Range（拖动进度）。m3u8 播放列表中的分片地址改写为经过本服务转发的地址（带签名，只能转发列表中出现过的地址）。
 */
internal const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
private val inlinePlaylistPrefix = Regex("^data:(?:application/(?:vnd\\.apple\\.mpegurl|x-mpegurl)|audio/(?:mpegurl|x-mpegurl)|/[^,;]*\\.m3u8\\?);base64,", RegexOption.IGNORE_CASE)

internal fun isInlinePlaylist(url: String): Boolean = inlinePlaylistPrefix.containsMatchIn(url)

private fun Response.mediaType() = header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()

private val hlsMediaTypes = setOf(
    "application/vnd.apple.mpegurl", "application/x-mpegurl", "application/mpegurl",
    "audio/mpegurl", "audio/x-mpegurl",
)

private val directMediaExtensions = setOf(
    "mp4", "m4v", "m4a", "mp3", "aac", "ogg", "oga", "opus",
    "wav", "flac", "webm", "mkv", "mov", "3gp", "amr", "wma",
)

internal enum class MediaStreamType(val wireName: String) {
    HLS("hls"),
    DASH("dash"),
    FLV("flv"),
    TS("ts"),
    DIRECT("direct"),
}

internal const val MAX_DISGUISED_TS_PEEK = 16_384L

/**
 * 伪装图片头 TS 分片剥离条件：仅对子分片的完整 200 响应，或原生 HLS（iOS Safari / 新版 Chromium）
 * 发出的开放式 `Range: bytes=0-` 响应执行前导嗅探；有界 Range（如 #EXT-X-BYTERANGE）不做剥离避免偏移错位。
 */
internal fun shouldStripDisguisedTsHeader(
    isChildSegment: Boolean,
    range: String?,
    statusCode: Int,
    contentRange: String?,
): Boolean {
    if (!isChildSegment) return false
    val openFromStart = range == null || range.trim().equals("bytes=0-", ignoreCase = true)
    if (!openFromStart) return false
    if (statusCode == 200) return true
    return statusCode == 206 && contentRange.orEmpty().startsWith("bytes 0-", ignoreCase = true)
}

private fun pathExtension(path: String): String {
    val file = path.substringAfterLast('/')
    val dot = file.lastIndexOf('.')
    if (dot < 0 || dot == file.lastIndex) return ""
    return file.substring(dot + 1).lowercase()
}

internal fun isKnownDirectMediaPath(path: String): Boolean = pathExtension(path) in directMediaExtensions

internal fun Response.hasDirectMediaType(): Boolean {
    val type = mediaType()
    if (type == "video/x-flv" || type == "video/mp2t") return false
    return (type.startsWith("audio/") || type.startsWith("video/")) && !type.contains("mpegurl")
}

private fun Response.hasDirectMediaExtension(): Boolean = isKnownDirectMediaPath(request.url.encodedPath)

internal fun Response.isHlsPlaylist(): Boolean {
    val type = mediaType()
    val path = request.url.encodedPath
    val playlistPath = path.endsWith(".m3u8", true) || path.endsWith(".m3u", true)
    return isSuccessful && (type.contains("mpegurl") ||
        (playlistPath && !type.startsWith("audio/") && !type.startsWith("video/")))
}

internal fun Response.isDashManifestHint(): Boolean {
    val type = mediaType()
    val path = request.url.encodedPath
    return isSuccessful && (type == "application/dash+xml" ||
        (path.endsWith(".mpd", true) && !type.startsWith("audio/") && !type.startsWith("video/")))
}

private fun Response.couldBeTextPlaylist(): Boolean {
    val type = mediaType()
    if (type.contains("mpegurl") || type == "application/dash+xml" || type == "application/xml") return true
    if (type.startsWith("audio/") || type.startsWith("video/") || type.startsWith("image/")) return false
    return type.isEmpty() ||
        type.startsWith("text/") ||
        type == "application/octet-stream" ||
        type == "application/x-unknown" ||
        type == "binary/octet-stream"
}

internal fun startsWithExtM3u(bytes: ByteArray): Boolean {
    val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
    if (!text.startsWith("#EXTM3U", ignoreCase = true)) return false
    val next = text.getOrNull(7)
    return next == null || next == '\r' || next == '\n' || next == ' ' || next == '\t'
}

internal fun Response.peekLeadingBytes(maxBytes: Long): ByteArray {
    val peek = body.source().peek()
    val buf = Buffer()
    while (buf.size < maxBytes) {
        val read = peek.read(buf, maxBytes - buf.size)
        if (read < 0L) break
    }
    return buf.readByteArray()
}

/** 非破坏性嗅探：校验响应前导字节为 #EXTM3U，兼容 text/plain、application/octet-stream 与动态接口（如 .php/.asp）。 */
internal fun Response.peekIsHlsPlaylist(): Boolean {
    if (!isSuccessful) return false
    if (code == 206 && !header("Content-Range").orEmpty().startsWith("bytes 0-", ignoreCase = true)) return false
    if (!couldBeTextPlaylist()) return false
    return startsWithExtM3u(peekLeadingBytes(64L))
}

/** 非破坏性嗅探：校验响应前导字节为 DASH `<MPD` 清单。 */
internal fun Response.peekIsDashManifest(): Boolean {
    if (!isSuccessful) return false
    if (code == 206 && !header("Content-Range").orEmpty().startsWith("bytes 0-", ignoreCase = true)) return false
    if (!couldBeTextPlaylist()) return false
    return startsWithDashMpd(peekLeadingBytes(512L))
}

/** 非破坏性嗅探：校验响应是否为 FLV 容器头（FLV\x01）。 */
internal fun Response.peekIsFlvStream(): Boolean {
    if (!isSuccessful) return false
    val type = mediaType()
    if (type == "video/x-flv") return true
    if (code == 206 && !header("Content-Range").orEmpty().startsWith("bytes 0-", ignoreCase = true)) return false
    if (type.startsWith("text/") || type.contains("mpegurl") || type == "application/dash+xml") return false
    return startsWithFlvHeader(peekLeadingBytes(16L))
}

/** 明确声明为 HLS/DASH 列表却未以有效清单头开头时，视为无效列表而非可播媒体。 */
private fun Response.isInvalidExpectedPlaylist(): Boolean {
    if (!isSuccessful) return false
    val type = mediaType()
    val path = request.url.encodedPath
    val playlistPath = path.endsWith(".m3u8", true) || path.endsWith(".m3u", true) || path.endsWith(".mpd", true)
    return type.contains("mpegurl") || type == "application/dash+xml" ||
        (playlistPath && (type.startsWith("text/") || type == "application/json" || type == "application/xhtml+xml"))
}

// A HEAD response can be missing or differ from GET. Only a confirmed direct-media redirect overrides the URL hint.
internal fun Response.confirmsMp4Redirect(): Boolean = confirmsDirectMediaRedirect()

internal fun Response.confirmsDirectMediaRedirect(): Boolean {
    if (!isSuccessful || request.method != "HEAD" || generateSequence(priorResponse) { it.priorResponse }.none { it.isRedirect }) {
        return false
    }
    val type = mediaType()
    return hasDirectMediaType() ||
        ((type.isEmpty() || type == "application/octet-stream") && hasDirectMediaExtension())
}

internal suspend fun checkMp4Redirect(check: suspend () -> Boolean): Boolean = checkMediaHead(false, check)

internal suspend fun checkMediaHead(fallback: Boolean, check: suspend () -> Boolean): Boolean = withTimeoutOrNull(3_000) {
    try {
        check()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fallback
    }
} ?: fallback

private val uriAttr = Regex("""URI="([^"]+)"""")
private val drmMethodPattern = Regex("""\bMETHOD=(SAMPLE-AES(?:-[A-Z0-9]+)?)\b""", RegexOption.IGNORE_CASE)
private val drmKeyFormatPattern = Regex(
    """\bKEYFORMAT="(?:com\.apple\.streamingkeydelivery|urn:uuid:[0-9a-f-]+|com\.microsoft\.playready)"""",
    RegexOption.IGNORE_CASE,
)
private val inlineKeyDataUri = Regex(
    """^data:(?:application/octet-stream|text/plain|application/vnd\.apple\.mpegkey)?;base64,[A-Za-z0-9+/=]+$""",
    RegexOption.IGNORE_CASE,
)

internal fun rewriteHlsPlaylist(text: String, proxy: (String) -> String): String = text.lineSequence().joinToString("\n") { line ->
    val trimmed = line.trim()
    when {
        trimmed.isEmpty() -> line
        trimmed.startsWith("#EXT-X-KEY:", ignoreCase = true) || trimmed.startsWith("#EXT-X-SESSION-KEY:", ignoreCase = true) -> {
            if (drmMethodPattern.containsMatchIn(trimmed) || drmKeyFormatPattern.containsMatchIn(trimmed)) {
                throw BadRequestException("该音视频受 DRM 加密保护，暂不支持直接播放")
            }
            uriAttr.replace(line) { match ->
                val raw = match.groupValues[1].trim()
                if (inlineKeyDataUri.matches(raw)) match.value
                else "URI=\"${proxy(raw)}\""
            }
        }
        trimmed.startsWith("#") -> uriAttr.replace(line) { match -> "URI=\"${proxy(match.groupValues[1])}\"" }
        else -> proxy(trimmed)
    }
}

internal fun decodeInlinePlaylist(url: String): String {
    val rawUrl = stripUrlOptions(url)
    val prefix = inlinePlaylistPrefix.find(rawUrl) ?: throw BadRequestException("播放列表格式无效")
    val offset = prefix.range.last + 1
    if (rawUrl.length - offset > ((MAX_PLAYLIST_BYTES + 2) / 3) * 4) throw BadRequestException("播放列表过大")
    val bytes = try {
        Base64.getDecoder().decode(rawUrl.substring(offset))
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("播放列表格式无效")
    }
    if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
    val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    if (text.lineSequence().firstOrNull()?.trim() != "#EXTM3U") throw BadRequestException("播放列表格式无效")
    return text
}

private val skippedMediaForwardHeaders = setOf(
    "cookie", "range", "host", "content-length", "connection", "keep-alive",
    "cache-control", "accept-encoding", CookieManager.cookieJarHeader.lowercase(), "proxy",
)

private val crossSiteAuthHeaders = setOf("authorization", "proxy-authorization")

internal fun filterForwardedMediaHeaders(headers: Map<String, String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    headers.forEach { (name, value) ->
        val normalized = name.trim().lowercase()
        if (normalized.isNotEmpty()
            && normalized !in skippedMediaForwardHeaders
            && !normalized.startsWith("proxy-")
        ) {
            out.keys.removeIf { it.equals(name, ignoreCase = true) }
            out[name] = value
        }
    }
    return out
}

private fun explicitUrlOptionHeaders(target: String): Map<String, String> {
    val matcher = AnalyzeUrl.paramPattern.matcher(target)
    if (!matcher.find()) return emptyMap()
    val option = AnalyzeUrl.decodeOptions(target.substring(matcher.end())) ?: return emptyMap()
    val raw = option.getHeaderMap() ?: return emptyMap()
    val parsed = LinkedHashMap<String, String>()
    raw.forEach { (k, v) ->
        if (k != null && v != null) parsed[k.toString()] = v.toString()
    }
    return filterForwardedMediaHeaders(parsed)
}

private fun sameRegistrableSite(first: HttpUrl?, second: HttpUrl): Boolean {
    if (first == null) return false
    if (first.host.equals(second.host, ignoreCase = true)) return true
    val a = NetworkUtils.getSubDomainOrNull(first.toString()) ?: return false
    val b = NetworkUtils.getSubDomainOrNull(second.toString()) ?: return false
    return a.equals(b, ignoreCase = true)
}

internal fun isPlayableTarget(url: String): Boolean =
    url.isNotEmpty() && (isInlinePlaylist(url) || stripUrlOptions(url).toHttpUrlOrNull() != null)

internal fun extractMediaUrl(raw: String): String =
    detectVideoUrl(raw)
        ?: detectAudioUrl(raw)
        ?: raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

class AudioService(private val shelfService: ShelfService) {

    /** 上游响应（调用方负责关闭） */
    sealed interface Upstream {
        val refreshed: Boolean
        data class Media(
            val response: Response,
            override val refreshed: Boolean = false,
            val skipLeadingBytes: Int = 0,
            val overrideContentType: String? = null,
        ) : Upstream
        data class Playlist(val text: String, override val refreshed: Boolean = false) : Upstream
        data class DashManifest(val text: String, override val refreshed: Boolean = false) : Upstream
    }

    /** 正文中的音频/视频播放地址（取第一行非空内容）；缓存中若存有历史错误文案则自动重拉一次 */
    private suspend fun audioUrl(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): String {
        var loaded = shelfService.rawChapterContent(user, bookId, index, refresh)
        // 一般正文就是地址；聚合书源的短剧/有声可能是“开启播放…播放直链：<网址>”
        var url = extractMediaUrl(loaded.content)
        if (!refresh && loaded.fromCache && !isPlayableTarget(url)) {
            val retried = runCatching { shelfService.rawChapterContent(user, bookId, index, refresh = true) }.getOrNull()
            if (retried != null) {
                val retriedUrl = extractMediaUrl(retried.content)
                if (isPlayableTarget(retriedUrl)) {
                    loaded = retried
                    url = retriedUrl
                }
            }
        }
        if (url.isEmpty()) {
            throw BadRequestException("正文为空，未获取到播放地址")
        }
        if (!isPlayableTarget(url)) {
            throw BadRequestException("播放地址格式无效：${url.take(80)}")
        }
        return url
    }

    private fun resolveInfoTarget(bookType: Int, raw: String): Triple<String?, String, Map<String, Any>?> {
        val isMixedBook = (bookType and (BookType.audio or BookType.video)) == 0
        if (raw.isBlank()) return Triple(null, "", null)
        val videoUrl = detectVideoUrl(raw)
        val audioUrl = detectAudioUrl(raw)
        val trimmed = raw.trim()
        val singlePlayable = trimmed.takeIf { isPlayableUrlLine(it) && isPlayableTarget(it) }
        if (isMixedBook && videoUrl == null && audioUrl == null && singlePlayable == null) {
            return when {
                detectImageChapter(raw) -> Triple("image", "", mapOf("hls" to false, "chapterType" to "image"))
                detectTextChapter(raw) -> Triple("text", "", mapOf("hls" to false, "chapterType" to "text"))
                else -> Triple(null, extractMediaUrl(raw), null)
            }
        }
        val chapterType = if (isMixedBook) {
            when {
                videoUrl != null -> "video"
                audioUrl != null -> "audio"
                else -> null
            }
        } else null
        val url = videoUrl ?: audioUrl ?: singlePlayable ?: extractMediaUrl(raw)
        return Triple(chapterType, url, null)
    }

    /** 播放信息：是否为 m3u8（前端需要用 hls.js 播放）；混合型书源按本章实际内容附带 chapterType */
    suspend fun info(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean, playback: Boolean = false): Map<String, Any> {
        var loaded = shelfService.rawChapterContent(user, bookId, index, refresh)
        var (chapterType, url, nonMediaResponse) = resolveInfoTarget(loaded.bookType, loaded.content)
        if (nonMediaResponse != null) return nonMediaResponse
        if (!refresh && loaded.fromCache && !isPlayableTarget(url)) {
            val retried = runCatching { shelfService.rawChapterContent(user, bookId, index, refresh = true) }.getOrNull()
            if (retried != null) {
                val (rType, rUrl, rNonMedia) = resolveInfoTarget(retried.bookType, retried.content)
                if (rNonMedia != null) return rNonMedia
                if (isPlayableTarget(rUrl)) {
                    loaded = retried
                    chapterType = rType
                    url = rUrl
                }
            }
        }
        if (loaded.content.isBlank() || url.isEmpty()) {
            throw BadRequestException("正文为空，未获取到播放地址")
        }
        if (!isPlayableTarget(url)) {
            throw BadRequestException("播放地址格式无效：${url.take(80)}")
        }
        val path = stripUrlOptions(url).substringBefore('?').substringBefore('#')
        val hintType = streamHintForPath(url, path)
        val streamType = when {
            isInlinePlaylist(url) -> MediaStreamType.HLS
            !playback -> hintType
            hintType == MediaStreamType.DIRECT && isKnownDirectMediaPath(path) -> MediaStreamType.DIRECT
            hintType == MediaStreamType.FLV || hintType == MediaStreamType.TS -> hintType
            else -> chapterStreamType(user, ChapterMedia(bookId, index), url, hintType)
        }
        val (lyric, danmaku) = shelfService.chapterSubContent(user, bookId, index)
        val result = LinkedHashMap<String, Any>()
        result["hls"] = (streamType == MediaStreamType.HLS)
        result["streamType"] = streamType.wireName
        if (chapterType != null) result["chapterType"] = chapterType
        if (lyric != null) result["hasLyric"] = true
        if (danmaku != null) result["hasDanmaku"] = true
        return result
    }

    suspend fun subContent(user: UserPrincipal, bookId: Long, index: Int): Map<String, String?> {
        val (lyric, danmaku) = shelfService.chapterSubContent(user, bookId, index)
        return mapOf("lyric" to lyric, "danmaku" to danmaku)
    }

    internal suspend fun probeDirectStreamType(user: UserPrincipal, source: BaseSource?, url: String): MediaStreamType {
        val path = stripUrlOptions(url).substringBefore('?').substringBefore('#')
        val hintType = streamHintForPath(url, path)
        return when {
            isInlinePlaylist(url) -> MediaStreamType.HLS
            hintType == MediaStreamType.DIRECT && isKnownDirectMediaPath(path) -> MediaStreamType.DIRECT
            hintType == MediaStreamType.FLV || hintType == MediaStreamType.TS -> hintType
            else -> probeStreamTypeWithContext(user, source, null, null, url, hintType)
        }
    }

    private fun streamHintForPath(url: String, path: String): MediaStreamType = when {
        isInlinePlaylist(url) ||
            path.endsWith(".m3u8", true) ||
            path.endsWith(".m3u", true) ||
            Regex("""/(?:m3u8|hls)(?:/|$)""", RegexOption.IGNORE_CASE).containsMatchIn(path) -> MediaStreamType.HLS
        path.endsWith(".mpd", true) ||
            Regex("""/mpd(?:/|$)""", RegexOption.IGNORE_CASE).containsMatchIn(path) -> MediaStreamType.DASH
        path.endsWith(".flv", true) -> MediaStreamType.FLV
        path.endsWith(".ts", true) -> MediaStreamType.TS
        else -> MediaStreamType.DIRECT
    }

    private suspend fun chapterStreamType(
        user: UserPrincipal,
        media: ChapterMedia,
        url: String,
        hint: MediaStreamType,
    ): MediaStreamType {
        val (source, book, chapter) = try {
            shelfService.chapterContext(user, media.bookId, media.index)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return hint
        }
        return probeStreamTypeWithContext(user, source, book, chapter, url, hint)
    }

    private suspend fun probeStreamTypeWithContext(
        user: UserPrincipal,
        source: BaseSource?,
        book: Book?,
        chapter: BookChapter?,
        url: String,
        hint: MediaStreamType,
    ): MediaStreamType = withTimeoutOrNull(3_000) {
        try {
            if (ScriptUrls.hasScript(url)) return@withTimeoutOrNull hint
            // A playback hint should not run the source's header script a second time.
            if (source != null && ScriptUrls.hasScript(source.header)) return@withTimeoutOrNull hint
            val ctx = EngineContext(user.id).apply { suppressUi = true }
            runEngine(user.id, ctx = ctx) {
                val analyzeUrl = AnalyzeUrl(
                    url,
                    source = source,
                    ruleData = book,
                    chapter = chapter,
                    coroutineContext = coroutineContext,
                )
                val headDecision: MediaStreamType? = analyzeUrl.getHeadResponseAwait()?.use { response ->
                    val type = response.mediaType()
                    when {
                        !response.isSuccessful -> null
                        hint == MediaStreamType.HLS -> when {
                            response.confirmsDirectMediaRedirect() || response.hasDirectMediaType() -> MediaStreamType.DIRECT
                            response.isDashManifestHint() -> MediaStreamType.DASH
                            type == "video/x-flv" -> MediaStreamType.FLV
                            else -> MediaStreamType.HLS
                        }
                        hint == MediaStreamType.DASH -> when {
                            response.confirmsDirectMediaRedirect() || response.hasDirectMediaType() -> MediaStreamType.DIRECT
                            response.isHlsPlaylist() -> MediaStreamType.HLS
                            else -> MediaStreamType.DASH
                        }
                        response.isHlsPlaylist() || type in hlsMediaTypes -> MediaStreamType.HLS
                        response.isDashManifestHint() -> MediaStreamType.DASH
                        type == "video/x-flv" -> MediaStreamType.FLV
                        type == "video/mp2t" -> MediaStreamType.TS
                        response.hasDirectMediaType() -> MediaStreamType.DIRECT
                        (type.isEmpty() || type == "application/octet-stream") &&
                            response.hasDirectMediaExtension() -> MediaStreamType.DIRECT
                        else -> null
                    }
                }
                if (headDecision != null) return@runEngine headDecision
                // HEAD 不可用（如 405/501）或返回模糊类型（如 .php/.asp 的 text/plain 或 octet-stream）时，做 512 字节 Range GET 嗅探。
                analyzeUrl.getRangePeekResponseAwait(511)?.use { response ->
                    val type = response.mediaType()
                    when {
                        !response.isSuccessful -> hint
                        response.peekIsHlsPlaylist() -> MediaStreamType.HLS
                        response.peekIsDashManifest() -> MediaStreamType.DASH
                        response.peekIsFlvStream() -> MediaStreamType.FLV
                        type == "video/mp2t" -> MediaStreamType.TS
                        response.hasDirectMediaType() || response.hasDirectMediaExtension() -> MediaStreamType.DIRECT
                        response.isInvalidExpectedPlaylist() -> hint
                        else -> MediaStreamType.DIRECT
                    }
                } ?: hint
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            hint
        }
    } ?: hint

    /** segment 已由调用方校验签名；章节地址失效时自动刷新一次。 */
    internal suspend fun openMedia(
        user: UserPrincipal,
        chapter: ChapterMedia,
        range: String?,
        refresh: Boolean,
        segment: String?,
        segmentUrl: (String) -> String,
        dashPrefixUrl: ((HttpUrl, Map<String, String>) -> String)? = null,
    ): Upstream {
        if (segment != null) {
            return fetch(user, chapter, segment, range, false, isChildSegment = true, segmentUrl = segmentUrl, dashPrefixUrl = dashPrefixUrl)
        }
        val (bookId, index) = chapter
        // 同一集的请求排队发往上游：浏览器播放时会连续发出多个请求（首次加载、拖动进度的 Range 请求、出错重试），
        // 有的书源地址是后台“边请求边解密 / 转码”的接口，并发请求会让后台同时跑多个任务而失败
        return lockFor("${user.id}:$bookId:$index").withLock {
            val first = try {
                Result.success(fetch(user, chapter, audioUrl(user, bookId, index, refresh), range, refresh, isChildSegment = false, segmentUrl = segmentUrl, dashPrefixUrl = dashPrefixUrl))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            first.getOrNull()?.let { up ->
                if (up is Upstream.Playlist || up is Upstream.DashManifest) return@withLock up
                val response = (up as Upstream.Media).response
                // 416：请求的范围超出文件长度，与地址是否过期无关
                if (response.isSuccessful || response.code == 416 || refresh) return@withLock up
                response.close()
            }
            if (refresh) throw first.exceptionOrNull() ?: BadRequestException("音频加载失败")
            fetch(user, chapter, audioUrl(user, bookId, index, true), range, true, isChildSegment = false, segmentUrl = segmentUrl, dashPrefixUrl = dashPrefixUrl)
        }
    }

    internal suspend fun openDashSegment(
        user: UserPrincipal,
        chapter: ChapterMedia,
        targetSpec: String,
        range: String?,
    ): Upstream = fetch(user, chapter, targetSpec, range, refreshed = false, isChildSegment = true, segmentUrl = { it }, dashPrefixUrl = null)

    /** 供 java.openVideoPlayer 直接播放复用同一套上游请求、Range 与 HLS/DASH 分片签名代理逻辑。 */
    internal suspend fun openDirectMedia(
        user: UserPrincipal,
        source: BaseSource?,
        target: String,
        range: String?,
        isChildSegment: Boolean = false,
        segmentUrl: (String) -> String,
        dashPrefixUrl: ((HttpUrl, Map<String, String>) -> String)? = null,
    ): Upstream = fetchWithContext(user, source, null, null, target, range, refreshed = false, isChildSegment = isChildSegment, segmentUrl = segmentUrl, dashPrefixUrl = dashPrefixUrl)

    private val locks = ConcurrentHashMap<String, Mutex>()
    private fun lockFor(key: String): Mutex {
        if (locks.size > 2000) locks.entries.removeIf { !it.value.isLocked }
        return locks.computeIfAbsent(key) { Mutex() }
    }

    private suspend fun fetch(
        user: UserPrincipal,
        media: ChapterMedia,
        target: String,
        range: String?,
        refreshed: Boolean,
        isChildSegment: Boolean,
        segmentUrl: (String) -> String,
        dashPrefixUrl: ((HttpUrl, Map<String, String>) -> String)?,
    ): Upstream {
        val (source, book, chapter) = shelfService.chapterContext(user, media.bookId, media.index)
        return fetchWithContext(user, source, book, chapter, target, range, refreshed, isChildSegment, segmentUrl, dashPrefixUrl)
    }

    private suspend fun fetchWithContext(
        user: UserPrincipal,
        source: BaseSource?,
        book: Book?,
        chapter: BookChapter?,
        target: String,
        range: String?,
        refreshed: Boolean,
        isChildSegment: Boolean,
        segmentUrl: (String) -> String,
        dashPrefixUrl: ((HttpUrl, Map<String, String>) -> String)?,
    ): Upstream {
        // 加载音频/视频时不应弹出书源网页
        val ctx = EngineContext(user.id).apply { suppressUi = true }
        var pending: Response? = null
        try {
            return runEngine(user.id, 60_000, ctx = ctx) {
                if (isInlinePlaylist(target)) {
                    val base = chapter?.getAbsoluteURL()?.substringBefore(",{")?.toHttpUrlOrNull()
                        ?: book?.bookUrl?.toHttpUrlOrNull()
                        ?: source?.getKey()?.toHttpUrlOrNull()
                    val optionHeaders = explicitUrlOptionHeaders(target)
                    val explicitKeys = optionHeaders.keys.map { it.trim().lowercase() }.toSet()
                    return@runEngine Upstream.Playlist(
                        proxiedPlaylist(decodeInlinePlaylist(target), base, optionHeaders, explicitKeys, emptySet(), segmentUrl),
                        refreshed = refreshed,
                    )
                }
                val analyzeUrl = AnalyzeUrl(
                    target,
                    source = source,
                    ruleData = book,
                    chapter = chapter,
                    // 音频/视频可能很长：不限制整次请求的时间（每次读取仍有超时）
                    callTimeout = 0L,
                    coroutineContext = coroutineContext,
                )
                if (!range.isNullOrBlank()) {
                    analyzeUrl.headerMap.keys.removeIf { it.equals("Range", ignoreCase = true) }
                    analyzeUrl.headerMap["Range"] = range
                }
                val res = analyzeUrl.getResponseAwait().also { pending = it }
                if (res.peekIsHlsPlaylist()) {
                    val text = res.body.byteStream().let {
                        val bytes = it.readNBytes(MAX_PLAYLIST_BYTES + 1)
                        if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
                        bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                    }
                    if (text.lineSequence().firstOrNull()?.trim()?.equals("#EXTM3U", ignoreCase = true) != true) {
                        throw BadRequestException("播放列表格式无效")
                    }
                    val headers = filterForwardedMediaHeaders(analyzeUrl.headerMap)
                    val explicitKeys = explicitUrlOptionHeaders(target).keys.map { it.trim().lowercase() }.toSet()
                    val loginHeaderKeys = source?.getLoginHeaderMap()?.keys?.map { it.trim().lowercase() }?.toSet().orEmpty()
                    return@runEngine Upstream.Playlist(
                        proxiedPlaylist(text, res.request.url, headers, explicitKeys, loginHeaderKeys, segmentUrl),
                        refreshed = refreshed,
                    )
                }
                if (!isChildSegment && dashPrefixUrl != null && res.peekIsDashManifest()) {
                    val text = res.body.byteStream().let {
                        val bytes = it.readNBytes(MAX_PLAYLIST_BYTES + 1)
                        if (bytes.size > MAX_PLAYLIST_BYTES) throw BadRequestException("播放列表过大")
                        bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                    }
                    val headers = filterForwardedMediaHeaders(analyzeUrl.headerMap)
                    val explicitKeys = explicitUrlOptionHeaders(target).keys.map { it.trim().lowercase() }.toSet()
                    val loginHeaderKeys = source?.getLoginHeaderMap()?.keys?.map { it.trim().lowercase() }?.toSet().orEmpty()
                    val rewritten = rewriteDashManifest(
                        xmlText = text,
                        manifestUrl = res.request.url,
                        headers = headers,
                        explicitOptionKeys = explicitKeys,
                        loginHeaderKeys = loginHeaderKeys,
                        prefixProxyUrl = dashPrefixUrl,
                        exactChildProxyUrl = segmentUrl,
                    )
                    return@runEngine Upstream.DashManifest(rewritten, refreshed = refreshed)
                }
                if (res.isInvalidExpectedPlaylist()) {
                    throw BadRequestException("播放列表格式无效")
                }
                // 伪装图片头的 HLS TS 分片：对完整 200 或开放式 Range: bytes=0- 子分片做 16KB 非破坏性前导嗅探，命中 3x188 字节 0x47 同步周期才剥离伪装头。
                if (shouldStripDisguisedTsHeader(isChildSegment, range, res.code, res.header("Content-Range"))) {
                    val headBytes = res.peekLeadingBytes(MAX_DISGUISED_TS_PEEK)
                    val skip = findDisguisedTsOffset(headBytes, headBytes.size, res.mediaType())
                    if (skip > 0) {
                        return@runEngine Upstream.Media(
                            response = res,
                            refreshed = refreshed,
                            skipLeadingBytes = skip,
                            overrideContentType = "video/mp2t",
                        )
                    }
                }
                Upstream.Media(res, refreshed = refreshed)
            }.also { if (it is Upstream.Media) pending = null }
        } finally {
            // The engine's dispatcher can discard its result on cancellation before handing it back.
            pending?.close()
        }
    }

    private fun proxiedPlaylist(
        text: String,
        base: HttpUrl?,
        headers: Map<String, String>,
        explicitOptionKeys: Set<String>,
        loginHeaderKeys: Set<String>,
        segmentUrl: (String) -> String,
    ): String {
        fun proxy(raw: String): String {
            val target = raw.trim()
            val abs = target.toHttpUrlOrNull() ?: base?.resolve(target)
                ?: throw BadRequestException("播放列表包含不支持的地址")
            if (io.legado.web.security.ScriptUrls.hasScript(abs.toString()) || abs.toString().contains(",{")) {
                throw BadRequestException("播放列表包含不支持的地址")
            }
            val sameSite = sameRegistrableSite(base, abs)
            val forwarded = if (sameSite) {
                headers
            } else {
                headers.filterKeys { key ->
                    val normalized = key.trim().lowercase()
                    normalized in explicitOptionKeys ||
                        (normalized !in loginHeaderKeys && normalized !in crossSiteAuthHeaders)
                }
            }
            val spec = if (forwarded.isEmpty()) abs.toString() else "$abs," + compactGson.toJson(mapOf("headers" to forwarded))
            return segmentUrl(spec)
        }
        return rewriteHlsPlaylist(text, ::proxy)
    }
}
