package io.legado.web.service

import android.util.Base64
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setChapter
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.engine.runEngine
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.coroutineContext

private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
private const val MAX_IMAGE_CACHE_SECONDS = 7 * 86400
private const val DEFAULT_CACHE_MAX_BYTES = 64L * 1024 * 1024
private const val MAX_CACHED_ENTRY_BYTES = 4 * 1024 * 1024
private const val MAX_SERVER_CACHE_TTL_SECONDS = 600
private const val THUMB_HOST_FAIL_THRESHOLD = 2
private const val THUMB_HOST_COOLDOWN_MS = 20_000L
private const val THUMB_HOST_FAIL_WINDOW_MS = 30_000L
private val svgRoot = Regex("""\A\uFEFF?\s*(?:<\?xml\s[^?]*\?>\s*)?<svg(?=[\s/>])""")

data class ProxiedImage(val bytes: ByteArray, val contentType: String, val maxAgeSeconds: Int)

internal class UpstreamImageException(val status: Int) : IOException("图片下载失败: HTTP $status")

private data class ImageCacheKey(
    val userId: Long,
    val sourceId: Long?,
    val rssSourceId: Long?,
    val origin: String?,
    val bookId: Long?,
    val chapterIndex: Int?,
    val url: String,
    val cover: Boolean,
)

private data class CachedImage(
    val image: ProxiedImage,
    val expiresAtMs: Long,
)

private data class HostFailureState(
    val count: Int,
    val lastFailMs: Long,
    val coolUntilMs: Long,
)

class ProxyService(
    private val sourceService: SourceService,
    private val shelfService: ShelfService,
    private val maxImageBytes: Int = MAX_IMAGE_BYTES,
    private val maxCacheBytes: Long = DEFAULT_CACHE_MAX_BYTES,
    private val rssService: RssService? = null,
) {
    private val cacheLock = Any()
    private val imageCache = LinkedHashMap<ImageCacheKey, CachedImage>(64, 0.75f, true)
    private var cachedBytes: Long = 0L
    private val thumbHostFailures = ConcurrentHashMap<String, HostFailureState>()

    private fun thumbHostKey(userId: Long, rawUrl: String): String? {
        val host = rawUrl.substringBefore(",{").trim().toHttpUrlOrNull()?.host?.lowercase() ?: return null
        return "$userId:$host"
    }

    private fun checkThumbCooldown(userId: Long, rawUrl: String) {
        val key = thumbHostKey(userId, rawUrl) ?: return
        val st = thumbHostFailures[key] ?: return
        if (st.coolUntilMs > System.currentTimeMillis()) {
            throw UpstreamImageException(504)
        }
    }

    private fun recordThumbSuccess(userId: Long, rawUrl: String) {
        val key = thumbHostKey(userId, rawUrl) ?: return
        thumbHostFailures.remove(key)
    }

    private fun recordThumbFailure(userId: Long, rawUrl: String, cause: Throwable) {
        val isTimeoutOrUnreachable = (cause is UpstreamImageException && cause.status in setOf(502, 503, 504, 522, 524)) ||
            cause is kotlinx.coroutines.TimeoutCancellationException ||
            cause is InterruptedIOException ||
            cause is ConnectException ||
            cause is UnknownHostException ||
            cause.cause is InterruptedIOException ||
            cause.cause is ConnectException ||
            cause.cause is UnknownHostException
        if (!isTimeoutOrUnreachable) return
        val key = thumbHostKey(userId, rawUrl) ?: return
        val now = System.currentTimeMillis()
        if (thumbHostFailures.size > 512) {
            thumbHostFailures.entries.removeIf { now - it.value.lastFailMs > THUMB_HOST_FAIL_WINDOW_MS }
        }
        thumbHostFailures.compute(key) { _, prev ->
            val count = if (prev != null && now - prev.lastFailMs <= THUMB_HOST_FAIL_WINDOW_MS) prev.count + 1 else 1
            val coolUntil = if (count >= THUMB_HOST_FAIL_THRESHOLD) now + THUMB_HOST_COOLDOWN_MS else 0L
            HostFailureState(count, now, coolUntil)
        }
    }

    /**
     * 通过书源（带请求头、cookie、并发限制）获取图片，支持封面解密、正文图片解密 js、
     * 章节级 Referer 透传以及按账号隔离的有界服务端短期缓存。
     * @param sourceId 书源 id（可选）
     * @param bookId 书籍 id（正文图片解密与章节上下文使用）
     * @param cover 是否封面
     * @param chapterIndex 章节序号（用于透传章节 Referer 与 imageDecode 章节上下文）
     * @param refresh 是否跳过服务端短期缓存强制重新拉取
     */
    suspend fun image(
        user: UserPrincipal,
        url: String,
        sourceId: Long?,
        origin: String?,
        bookId: Long?,
        cover: Boolean,
        chapterIndex: Int? = null,
        refresh: Boolean = false,
        rssSourceId: Long? = null,
    ): ProxiedImage {
        val inline = url.startsWith("data:")
        if (!inline && !url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            throw BadRequestException("图片地址无效")
        }
        sourceService.requireTrustedUrls(user, url)
        val book: Book? = bookId?.let { runCatching { shelfService.engineBook(user, it) }.getOrNull() }
        val chapter: BookChapter? = if (!cover && book != null && chapterIndex != null) {
            runCatching { shelfService.engineChapter(user, bookId, chapterIndex) }.getOrNull()
        } else null
        val stored = sourceId?.let { runCatching { sourceService.get(user, it) }.getOrNull() }
            ?: (origin ?: book?.origin)?.let { sourceService.findByUrl(user, it) }
        val bookSource = stored?.source
        val rssSource = if (bookSource == null && rssSourceId != null) {
            rssService?.sourceForProxy(user, rssSourceId)
        } else null
        val baseSource: io.legado.app.data.entities.BaseSource? = bookSource ?: rssSource
        val decodeJs = if (cover) bookSource?.coverDecodeJs else bookSource?.getContentRule()?.imageDecode
        val chapterAbsUrl = chapter?.getAbsoluteURL()
            ?.substringBefore('#')
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val fallbackReferer = chapterAbsUrl
            ?: rssSource?.sourceUrl?.substringBefore("##")?.substringBefore('#')
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }

        val cacheKey = if (!inline && maxCacheBytes > 0) {
            ImageCacheKey(
                userId = user.id,
                sourceId = stored?.id,
                rssSourceId = if (rssSource != null) rssSourceId else null,
                origin = stored?.source?.bookSourceUrl ?: rssSource?.sourceUrl ?: origin ?: book?.origin,
                bookId = if (!decodeJs.isNullOrBlank()) bookId else null,
                chapterIndex = if (chapterAbsUrl != null || !decodeJs.isNullOrBlank()) chapterIndex else null,
                url = url,
                cover = cover,
            )
        } else null

        if (cacheKey != null && !refresh) {
            getCached(cacheKey)?.let { return it }
        }
        if (cover && !inline && !refresh) {
            checkThumbCooldown(user.id, url)
        }

        // 图片地址参数里的 js 会在加载时执行（与 App 相同），但加载图片不应弹出书源网页；
        // 封面/缩略图使用更短超时，避免慢图床长期占满浏览器 HTTP/1.1 连接池阻塞其它操作。
        val engineTimeoutMs = if (cover) 10_000L else 25_000L
        val reqReadTimeoutMs = if (cover) 6_000L else 15_000L
        val reqCallTimeoutMs = if (cover) 8_000L else 22_000L
        val ctx = io.legado.app.help.engine.EngineContext(user.id).apply { suppressUi = true }
        val result = try {
            runEngine(user.id, engineTimeoutMs, ctx = ctx) {
            val image = if (inline) {
                dataImage(url)
            } else {
                val analyzeUrl = AnalyzeUrl(
                    url,
                    baseUrl = fallbackReferer ?: "",
                    source = baseSource,
                    ruleData = book,
                    chapter = chapter,
                    readTimeout = reqReadTimeoutMs,
                    callTimeout = reqCallTimeoutMs,
                    coroutineContext = coroutineContext,
                )
                if (fallbackReferer != null &&
                    analyzeUrl.headerMap.keys.none { it.equals("Referer", ignoreCase = true) } &&
                    !(fallbackReferer.startsWith("https://", true) && analyzeUrl.url.startsWith("http://", true))
                ) {
                    analyzeUrl.headerMap["Referer"] = fallbackReferer
                }
                analyzeUrl.getResponseAwait().use { res ->
                    if (res.code in 400..599) throw UpstreamImageException(res.code)
                    if (!res.isSuccessful || res.code in 204..206 || res.header("Content-Range") != null) {
                        throw IOException("图片下载失败: HTTP ${res.code}")
                    }
                    ProxiedImage(
                        res.body.readBounded(maxImageBytes) { throw IOException("图片过大") },
                        res.header("Content-Type").orEmpty(),
                        res.imageMaxAge(),
                    )
                }
            }
            val decoded = if (!decodeJs.isNullOrBlank() && bookSource != null) {
                val rule = AnalyzeRule(book, bookSource).setCoroutineContext(coroutineContext).setChapter(chapter)
                rule.setContent(url)
                rule.evalJS(decodeJs, image.bytes) as? ByteArray
            } else null
            val bytes = decoded ?: image.bytes
            if (bytes.size > maxImageBytes) throw IOException("图片过大")
            if (bytes.isEmpty()) throw IOException("下载内容不是图片")
            val declared = image.contentType.toMediaTypeOrNull()?.takeIf { it.type == "image" && it.subtype != "*" }
            val detected = if (decoded != null || declared == null) sniff(bytes) else null
            // A known decoded format takes precedence. For other formats retain the image-only declaration.
            val type = when {
                declared == null -> detected
                detected == null || detected == "${declared.type}/${declared.subtype}" -> declared.toString()
                else -> detected
            }
            if (type == null) throw IOException("下载内容不是图片")
            image.copy(bytes = bytes, contentType = type)
        }
        } catch (cause: Throwable) {
            if (cover && !inline) recordThumbFailure(user.id, url, cause)
            throw cause
        }
        if (cover && !inline) recordThumbSuccess(user.id, url)
        if (cacheKey != null) {
            putCached(cacheKey, result)
        }
        return result
    }

    private fun getCached(key: ImageCacheKey): ProxiedImage? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val entry = imageCache[key] ?: return null
            if (entry.expiresAtMs <= now) {
                imageCache.remove(key)
                cachedBytes = (cachedBytes - entry.image.bytes.size).coerceAtLeast(0L)
                return null
            }
            val remainingSec = ((entry.expiresAtMs - now) / 1000L).toInt().coerceAtLeast(1)
            return entry.image.copy(maxAgeSeconds = minOf(entry.image.maxAgeSeconds, remainingSec))
        }
    }

    private fun putCached(key: ImageCacheKey, image: ProxiedImage) {
        if (image.maxAgeSeconds <= 0 || image.bytes.size > MAX_CACHED_ENTRY_BYTES || image.bytes.size > maxCacheBytes) {
            synchronized(cacheLock) {
                imageCache.remove(key)?.let { old ->
                    cachedBytes = (cachedBytes - old.image.bytes.size).coerceAtLeast(0L)
                }
            }
            return
        }
        val ttlSec = minOf(image.maxAgeSeconds, MAX_SERVER_CACHE_TTL_SECONDS)
        val expiresAt = System.currentTimeMillis() + ttlSec * 1000L
        synchronized(cacheLock) {
            imageCache.remove(key)?.let { old ->
                cachedBytes = (cachedBytes - old.image.bytes.size).coerceAtLeast(0L)
            }
            imageCache[key] = CachedImage(image, expiresAt)
            cachedBytes += image.bytes.size
            val iter = imageCache.entries.iterator()
            while (cachedBytes > maxCacheBytes && iter.hasNext()) {
                val eldest = iter.next()
                iter.remove()
                cachedBytes = (cachedBytes - eldest.value.image.bytes.size).coerceAtLeast(0L)
            }
        }
    }

    private fun dataImage(url: String): ProxiedImage {
        val comma = url.indexOf(',')
        val suffix = ";base64"
        if (comma < 5 + suffix.length || !url.regionMatches(comma - suffix.length, suffix, 0, suffix.length)) {
            throw BadRequestException("图片地址无效")
        }
        if (url.length - comma - 1 > (maxImageBytes.toLong() + 2) / 3 * 4) {
            throw BadRequestException("图片过大")
        }
        val bytes = try {
            Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            throw BadRequestException("图片地址无效")
        }
        if (bytes.size > maxImageBytes) throw BadRequestException("图片过大")
        return ProxiedImage(bytes, url.substring(5, comma - suffix.length), MAX_IMAGE_CACHE_SECONDS)
    }

    private fun Response.imageMaxAge(): Int {
        val control = cacheControl
        if (control.noStore || control.noCache || headers.values("Vary").any { value ->
                value.split(',').any { !it.trim().equals("Accept-Encoding", ignoreCase = true) }
            }) return 0
        val maxAge = control.maxAgeSeconds
        if (maxAge < 0 && header("Expires") != null) return 0
        val age = header("Age")?.toLongOrNull()?.coerceAtLeast(0) ?: 0
        return ((if (maxAge < 0) MAX_IMAGE_CACHE_SECONDS else maxAge).toLong() - age)
            .coerceIn(0, MAX_IMAGE_CACHE_SECONDS.toLong()).toInt()
    }

    private fun sniff(b: ByteArray): String? {
        fun startsWith(vararg sig: Int) = b.size >= sig.size && sig.indices.all { (b[it].toInt() and 0xff) == sig[it] }
        return when {
            startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
            startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            startsWith(0x47, 0x49, 0x46) -> "image/gif"
            startsWith(0x52, 0x49, 0x46, 0x46) && b.size >= 12 && String(b, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            startsWith(0x42, 0x4D) -> "image/bmp"
            startsWith(0, 0, 1, 0) -> "image/x-icon"
            startsWith(0x49, 0x49, 0x2A, 0) || startsWith(0x4D, 0x4D, 0, 0x2A) -> "image/tiff"
            b.size >= 12 && String(b, 4, 8, Charsets.US_ASCII).let { it == "ftypavif" || it == "ftypavis" } -> "image/avif"
            svgRoot.containsMatchIn(String(b, 0, minOf(b.size, 512), Charsets.UTF_8)) -> "image/svg+xml"
            else -> null
        }
    }
}
