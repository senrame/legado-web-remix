package io.legado.web.local

import me.ag2s.umdlib.domain.UmdBook
import me.ag2s.umdlib.umd.UmdReader
import java.io.File

/**
 * UMD 解析，移植自 App 的 UmdFile：章节名、正文（UTF-16，段落以 U+2029 分隔）、封面。
 * 章节地址为 umd:{序号}。整本书解压后放在 [LocalBookCache] 里，读一章不用重新解析。
 */
object UmdParser {

    const val PREFIX = "umd:"

    data class Meta(val title: String, val author: String, val kind: String?)

    /** 文件头魔数 0xde9a9b89（小端） */
    fun looksLikeUmd(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val h = input.readNBytes(4)
            h.size == 4 && h[0] == 0x89.toByte() && h[1] == 0x9B.toByte() && h[2] == 0x9A.toByte() && h[3] == 0xDE.toByte()
        }
    }.getOrDefault(false)

    private fun open(file: File): UmdBook =
        try {
            file.inputStream().buffered().use { input -> UmdReader().read(input) }
        } catch (e: Exception) {
            throw LocalBookException("不是有效的 UMD 文件：${e.message}")
        }

    fun meta(file: File): Meta = LocalBookCache.read(file, ::open) { book ->
        val h = book.header
        Meta(h.title.orEmpty(), h.author.orEmpty(), h.bookType?.takeIf { it.isNotBlank() })
    }

    fun cover(file: File): ByteArray? = LocalBookCache.read(file, ::open) { it.cover?.coverData?.takeIf { data -> data.isNotEmpty() } }

    /** 章节名列表（下标即章节序号） */
    fun titles(file: File): List<String> = LocalBookCache.read(file, ::open) { book ->
        val chapters = book.chapters ?: return@read emptyList()
        chapters.titles.indices.map { chapters.getTitle(it).trim().take(200) }
    }

    /** 第 index 章的正文：每段一行 */
    fun content(file: File, index: Int): String = LocalBookCache.read(file, ::open) { book ->
        val chapters = book.chapters ?: throw LocalBookException("章节不存在")
        if (index !in chapters.titles.indices) throw LocalBookException("章节不存在")
        chapters.getContentString(index)
            .split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}
