package io.legado.web.service

import io.legado.app.utils.NetworkUtils
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.UserPrincipal
import io.legado.web.routes.compactGson
import io.legado.web.security.ScriptUrls
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.StringWriter
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * DASH MPD 播放列表的安全代理改写与目录前缀令牌注册表。
 *
 * - 解析 MPD XML 时禁用所有 DOCTYPE / 外部实体（防 XXE 与实体扩展攻击）。
 * - 由于 DASH `<SegmentTemplate>` 包含 `$Number$` / `$Time$` 等客户端动态替换变量，
 *   无法预先为每个分片签名单条 URL，因此为每个上游目录签发目录级作用域前缀令牌，
 *   请求分片时严格校验同源、同端口、路径前缀不越界、无 `..` 与脚本注入，并校验账号状态与密码版本。
 */
internal class DashPrefixRegistry(private val users: UserService) {

    data class Entry(
        val token: String,
        val userId: Long,
        val tokenVersion: Int,
        val expiresAt: Long,
        val scopeKey: String,
        val baseDirUrl: HttpUrl,
        val forwardedHeaders: Map<String, String>,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    companion object {
        private const val MAX_ENTRIES = 2000
    }

    fun register(
        userId: Long,
        tokenVersion: Int,
        expiresAt: Long,
        scopeKey: String,
        baseDirUrl: HttpUrl,
        forwardedHeaders: Map<String, String>,
    ): String {
        val now = Instant.now().epochSecond
        prune(now)
        val dir = normalizeDirectoryUrl(baseDirUrl)
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(
            token = token,
            userId = userId,
            tokenVersion = tokenVersion,
            expiresAt = expiresAt,
            scopeKey = scopeKey,
            baseDirUrl = dir,
            forwardedHeaders = forwardedHeaders,
        )
        return token
    }

    fun resolve(
        token: String?,
        expectedScopeKey: String,
        pathSegments: List<String>,
        rawQuery: String?,
    ): Pair<UserPrincipal, String> {
        val safeToken = token?.takeIf { it.length in 1..64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }
            ?: throw ForbiddenException()
        val entry = entries[safeToken] ?: throw ForbiddenException()
        val now = Instant.now().epochSecond
        if (entry.expiresAt <= now) {
            entries.remove(safeToken, entry)
            throw ForbiddenException()
        }
        if (entry.scopeKey != expectedScopeKey) throw ForbiddenException()
        val account = users.findActive(entry.userId)?.takeIf { it.tokenVersion == entry.tokenVersion }
            ?: throw ForbiddenException()
        if (pathSegments.isEmpty()) throw ForbiddenException()
        for (seg in pathSegments) {
            if (seg.isEmpty() || seg == "." || seg == ".." ||
                seg.contains('/') || seg.contains('\\') || seg.contains('\u0000') ||
                seg.contains(",{") || ScriptUrls.hasScript(seg)
            ) {
                throw ForbiddenException()
            }
        }
        val safeQuery = rawQuery?.takeIf { it.isNotEmpty() }?.also {
            if (it.contains(",{") || it.contains('\u0000') || ScriptUrls.hasScript(it)) throw ForbiddenException()
        }
        val relPath = pathSegments.joinToString("/") + (safeQuery?.let { "?$it" } ?: "")
        val resolved = entry.baseDirUrl.resolve(relPath) ?: throw ForbiddenException()
        if (!resolved.scheme.equals(entry.baseDirUrl.scheme, ignoreCase = true) ||
            !resolved.host.equals(entry.baseDirUrl.host, ignoreCase = true) ||
            resolved.port != entry.baseDirUrl.port ||
            !resolved.encodedPath.startsWith(entry.baseDirUrl.encodedPath)
        ) {
            throw ForbiddenException()
        }
        val targetStr = resolved.toString()
        if (targetStr.contains(",{") || ScriptUrls.hasScript(targetStr)) throw ForbiddenException()
        val spec = if (entry.forwardedHeaders.isEmpty()) {
            targetStr
        } else {
            "$targetStr," + compactGson.toJson(mapOf("headers" to entry.forwardedHeaders))
        }
        return UserPrincipal(account.id, account.username, account.role) to spec
    }

    private fun prune(nowEpochSec: Long) {
        entries.entries.removeIf { it.value.expiresAt <= nowEpochSec }
        if (entries.size >= MAX_ENTRIES) {
            val overflow = entries.size - MAX_ENTRIES + 1
            entries.values.sortedBy { it.expiresAt }.take(overflow).forEach { entries.remove(it.token) }
        }
    }
}

internal fun normalizeDirectoryUrl(url: HttpUrl): HttpUrl {
    val path = url.encodedPath
    val dirPath = if (path.endsWith("/")) path else path.substringBeforeLast('/') + "/"
    return url.newBuilder()
        .encodedPath(dirPath)
        .query(null)
        .fragment(null)
        .build()
}

internal fun startsWithDashMpd(bytes: ByteArray): Boolean {
    val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
    if (text.isEmpty() || !text.startsWith("<")) return false
    var rest = text
    while (true) {
        rest = rest.trimStart()
        when {
            rest.startsWith("<?xml", ignoreCase = true) -> {
                val end = rest.indexOf("?>")
                if (end < 0) return false
                rest = rest.substring(end + 2)
            }
            rest.startsWith("<!--") -> {
                val end = rest.indexOf("-->")
                if (end < 0) return false
                rest = rest.substring(end + 3)
            }
            else -> break
        }
    }
    if (!rest.startsWith("<MPD", ignoreCase = true)) return false
    val next = rest.getOrNull(4)
    return next == null || next.isWhitespace() || next == '>' || next == '/'
}

internal fun startsWithFlvHeader(bytes: ByteArray): Boolean =
    bytes.size >= 4 &&
        bytes[0] == 0x46.toByte() &&
        bytes[1] == 0x4C.toByte() &&
        bytes[2] == 0x56.toByte() &&
        bytes[3] == 0x01.toByte()

/**
 * 识别被伪装成图片（PNG/JPEG/GIF/BMP/WebP）的 HLS MPEG-TS 分片：
 * 仅在头部为图片魔数或 image/ 类型，且存在连续 3 个（满足长度时 4 个）188 字节间距的 0x47 TS 同步字节时返回偏移量。
 */
internal fun findDisguisedTsOffset(buf: ByteArray, length: Int, contentType: String): Int {
    val len = minOf(length, buf.size)
    if (len < 377) return 0
    // 真正的原生 TS 以连续 3 个 188 字节间距的 0x47 开头；GIF 首字节也是 0x47 ('G')，不能仅凭首字节短路
    if (buf[0] == 0x47.toByte() && buf[188] == 0x47.toByte() && buf[376] == 0x47.toByte()) return 0
    val isImage = contentType.startsWith("image/", ignoreCase = true) || looksLikeImageHeader(buf, len)
    if (!isImage) return 0
    val limit = len - 377
    for (pos in 1..limit) {
        if (buf[pos] == 0x47.toByte() &&
            buf[pos + 188] == 0x47.toByte() &&
            buf[pos + 376] == 0x47.toByte() &&
            (pos + 564 >= len || buf[pos + 564] == 0x47.toByte())
        ) {
            return pos
        }
    }
    return 0
}

private fun looksLikeImageHeader(buf: ByteArray, len: Int): Boolean {
    if (len >= 8 &&
        buf[0] == 0x89.toByte() && buf[1] == 0x50.toByte() && buf[2] == 0x4E.toByte() && buf[3] == 0x47.toByte() &&
        buf[4] == 0x0D.toByte() && buf[5] == 0x0A.toByte() && buf[6] == 0x1A.toByte() && buf[7] == 0x0A.toByte()
    ) return true
    if (len >= 3 && buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte() && buf[2] == 0xFF.toByte()) return true
    if (len >= 4 && buf[0] == 0x47.toByte() && buf[1] == 0x49.toByte() && buf[2] == 0x46.toByte() && buf[3] == 0x38.toByte()) return true
    if (len >= 2 && buf[0] == 0x42.toByte() && buf[1] == 0x4D.toByte()) return true
    if (len >= 12 &&
        buf[0] == 0x52.toByte() && buf[1] == 0x49.toByte() && buf[2] == 0x46.toByte() && buf[3] == 0x46.toByte() &&
        buf[8] == 0x57.toByte() && buf[9] == 0x45.toByte() && buf[10] == 0x42.toByte() && buf[11] == 0x50.toByte()
    ) return true
    return false
}

/**
 * 安全解析并改写 DASH MPD XML：
 * - 禁用外部实体 / DOCTYPE；
 * - 递归解析 `<BaseURL>` 继承链，将所有上游目录改写为受签名目录前缀 URL；
 * - 将绝对路径 `initialization` / `media` / `sourceURL` 属性同样纳入代理，不允许绕过代理直连上游。
 */
internal fun rewriteDashManifest(
    xmlText: String,
    manifestUrl: HttpUrl,
    headers: Map<String, String>,
    explicitOptionKeys: Set<String>,
    loginHeaderKeys: Set<String>,
    prefixProxyUrl: (baseDirUrl: HttpUrl, forwardedHeaders: Map<String, String>) -> String,
    exactChildProxyUrl: (spec: String) -> String,
): String {
    val cleanXml = xmlText.removePrefix("\uFEFF")
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isXIncludeAware = false
        isExpandEntityReferences = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }
    val doc: Document = try {
        factory.newDocumentBuilder().parse(ByteArrayInputStream(cleanXml.toByteArray(Charsets.UTF_8)))
    } catch (_: Exception) {
        throw BadRequestException("播放列表格式无效")
    }
    val root = doc.documentElement
    if (root == null || !root.localName.equals("MPD", ignoreCase = true)) {
        throw BadRequestException("播放列表格式无效")
    }

    val crossSiteAuth = setOf("authorization", "proxy-authorization")
    fun sameSite(first: HttpUrl, second: HttpUrl): Boolean {
        if (first.host.equals(second.host, ignoreCase = true)) return true
        val a = NetworkUtils.getSubDomainOrNull(first.toString()) ?: return false
        val b = NetworkUtils.getSubDomainOrNull(second.toString()) ?: return false
        return a.equals(b, ignoreCase = true)
    }

    fun headersFor(target: HttpUrl): Map<String, String> =
        if (sameSite(manifestUrl, target)) headers
        else headers.filterKeys { key ->
            val norm = key.trim().lowercase()
            norm in explicitOptionKeys || (norm !in loginHeaderKeys && norm !in crossSiteAuth)
        }

    fun validateUrl(raw: String, currentBase: HttpUrl): HttpUrl {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains(",{") || ScriptUrls.hasScript(trimmed)) {
            throw BadRequestException("播放列表包含不支持的地址")
        }
        return trimmed.toHttpUrlOrNull() ?: currentBase.resolve(trimmed)
            ?: throw BadRequestException("播放列表包含不支持的地址")
    }

    fun rewriteTree(el: Element, inheritedBase: HttpUrl) {
        var effectiveBase = inheritedBase
        val directBaseUrls = mutableListOf<Element>()
        var child = el.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE && (child as Element).localName.equals("BaseURL", ignoreCase = true)) {
                directBaseUrls.add(child)
            }
            child = child.nextSibling
        }
        if (directBaseUrls.isNotEmpty()) {
            // 仅保留首个有效 BaseURL 并改写为签名目录代理前缀
            val first = directBaseUrls.first()
            val resolved = validateUrl(first.textContent.orEmpty(), inheritedBase)
            effectiveBase = normalizeDirectoryUrl(resolved)
            first.textContent = prefixProxyUrl(effectiveBase, headersFor(effectiveBase))
            for (extra in directBaseUrls.drop(1)) {
                el.removeChild(extra)
            }
        } else if (el === root) {
            val dir = normalizeDirectoryUrl(manifestUrl)
            effectiveBase = dir
            val baseNode = doc.createElementNS(root.namespaceURI, "BaseURL")
            baseNode.textContent = prefixProxyUrl(dir, headersFor(dir))
            root.insertBefore(baseNode, root.firstChild)
        }

        // 禁止未代理的外部 xlink:href 间接请求
        if (el.hasAttributeNS("http://www.w3.org/1999/xlink", "href")) {
            el.removeAttributeNS("http://www.w3.org/1999/xlink", "href")
        }
        if (el.hasAttribute("xlink:href")) {
            el.removeAttribute("xlink:href")
        }

        // 改写可能包含绝对 URL 或根相对路径（/path）的属性（initialization / media / sourceURL）
        for (attrName in listOf("initialization", "media", "sourceURL")) {
            val raw = el.getAttribute(attrName).trim()
            if (raw.isEmpty()) continue
            val isAbsoluteOrRoot = raw.startsWith("http://", true) ||
                raw.startsWith("https://", true) ||
                raw.startsWith("//") ||
                raw.startsWith("/")
            if (isAbsoluteOrRoot) {
                if (!raw.contains('$')) {
                    val abs = validateUrl(raw, effectiveBase)
                    val fwd = headersFor(abs)
                    val spec = if (fwd.isEmpty()) abs.toString() else "$abs," + compactGson.toJson(mapOf("headers" to fwd))
                    el.setAttribute(attrName, exactChildProxyUrl(spec))
                } else {
                    val templateUrl = when {
                        raw.startsWith("//") -> "${effectiveBase.scheme}:$raw"
                        raw.startsWith("/") -> {
                            val defaultPort = (effectiveBase.scheme == "http" && effectiveBase.port == 80) ||
                                (effectiveBase.scheme == "https" && effectiveBase.port == 443)
                            val portPart = if (defaultPort) "" else ":${effectiveBase.port}"
                            "${effectiveBase.scheme}://${effectiveBase.host}$portPart$raw"
                        }
                        else -> raw
                    }
                    val firstDollar = templateUrl.indexOf('$')
                    val splitIdx = templateUrl.lastIndexOf('/', firstDollar)
                    if (splitIdx <= 8) throw BadRequestException("播放列表包含不支持的地址")
                    val dirRaw = templateUrl.substring(0, splitIdx + 1)
                    val tail = templateUrl.substring(splitIdx + 1)
                    if (dirRaw.contains('$') || tail.isEmpty() || tail.contains("..") || tail.contains('\\')) {
                        throw BadRequestException("播放列表包含不支持的地址")
                    }
                    val dirUrl = dirRaw.toHttpUrlOrNull() ?: throw BadRequestException("播放列表包含不支持的地址")
                    val proxyBase = prefixProxyUrl(dirUrl, headersFor(dirUrl))
                    el.setAttribute(attrName, proxyBase + tail)
                }
            }
        }

        var next = el.firstChild
        while (next != null) {
            val cur = next
            next = cur.nextSibling
            if (cur.nodeType == Node.ELEMENT_NODE && !(cur as Element).localName.equals("BaseURL", ignoreCase = true)) {
                rewriteTree(cur, effectiveBase)
            }
        }
    }

    rewriteTree(root, normalizeDirectoryUrl(manifestUrl))

    val tf = TransformerFactory.newInstance().apply {
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    }
    val writer = StringWriter()
    tf.newTransformer().apply {
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
    }.transform(DOMSource(doc), StreamResult(writer))
    return writer.toString()
}
