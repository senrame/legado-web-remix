package io.legado.web.service

import android.util.Base64
import io.legado.app.data.entities.Book
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.engine.runEngine
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.coroutineContext

private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
private const val MAX_IMAGE_CACHE_SECONDS = 7 * 86400
private val svgRoot = Regex("""\A\uFEFF?\s*(?:<\?xml\s[^?]*\?>\s*)?<svg(?=[\s/>])""")

data class ProxiedImage(val bytes: ByteArray, val contentType: String, val maxAgeSeconds: Int)

internal class UpstreamImageException(val status: Int) : IOException("图片下载失败: HTTP $status")

class ProxyService(
    private val sourceService: SourceService,
    private val shelfService: ShelfService,
    private val maxImageBytes: Int = MAX_IMAGE_BYTES,
) {

    /**
     * 通过书源（带请求头、cookie、并发限制）获取图片，支持封面解密和正文图片解密 js
     * @param sourceId 书源 id（可选）
     * @param bookId 书籍 id（正文图片解密时使用）
     * @param cover 是否封面
     */
    suspend fun image(
        user: UserPrincipal,
        url: String,
        sourceId: Long?,
        origin: String?,
        bookId: Long?,
        cover: Boolean,
    ): ProxiedImage {
        val inline = url.startsWith("data:")
        if (!inline && !url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            throw BadRequestException("图片地址无效")
        }
        sourceService.requireTrustedUrls(user, url)
        val book: Book? = bookId?.let { runCatching { shelfService.engineBook(user, it) }.getOrNull() }
        val stored = sourceId?.let { runCatching { sourceService.get(user, it) }.getOrNull() }
            ?: (origin ?: book?.origin)?.let { sourceService.findByUrl(user, it) }
        val source = stored?.source
        // 图片地址参数里的 js 会在加载时执行（与 App 相同），但加载图片不应弹出书源网页
        val ctx = io.legado.app.help.engine.EngineContext(user.id).apply { suppressUi = true }
        return runEngine(user.id, 60_000, ctx = ctx) {
            val image = if (inline) {
                dataImage(url)
            } else {
                val analyzeUrl = AnalyzeUrl(url, source = source, ruleData = book, coroutineContext = coroutineContext)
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
            val decodeJs = if (cover) source?.coverDecodeJs else source?.getContentRule()?.imageDecode
            val decoded = if (!decodeJs.isNullOrBlank() && source != null) {
                val rule = AnalyzeRule(book, source).setCoroutineContext(coroutineContext)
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
