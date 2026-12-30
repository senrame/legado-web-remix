package io.legado.web

import io.legado.app.lib.mobi.KF6Book
import io.legado.app.lib.mobi.MobiReader
import io.legado.web.local.LocalBookCache
import io.legado.web.local.MobiParser
import io.legado.web.local.PdfParser
import io.legado.web.local.UmdParser
import me.ag2s.umdlib.domain.UmdBook
import me.ag2s.umdlib.domain.UmdCover
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalBookFormatsTest {

    private fun tmp(suffix: String) = File.createTempFile("lbfmt-", suffix).apply { deleteOnExit() }

    /** 1x1 的 JPEG */
    private val jpeg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0x10, 'J'.code.toByte(), 'F'.code.toByte(),
        'I'.code.toByte(), 'F'.code.toByte(), 0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0xFF.toByte(), 0xD9.toByte(),
    )

    private fun mobiFixture(): File {
        val title = "Fixture".toByteArray()
        val text = "<html><title>Opening</title><p>Chapter body</p><img recindex='1'><mbp:pagebreak/>End</html>".toByteArray()
        val header = ByteBuffer.allocate(272 + title.size).apply {
            putShort(0, 1) // Uncompressed PalmDOC, one text record.
            putShort(8, 1)
            putShort(10, 4096)
            position(16); put("MOBI".toByteArray())
            putInt(20, 232); putInt(28, 65001); putInt(36, 6)
            putInt(84, 272); putInt(88, title.size); putInt(108, 2)
            putInt(128, 64); putInt(244, -1)
            position(248); put("EXTH".toByteArray())
            putInt(24); putInt(1); putInt(201); putInt(12); putInt(0)
            put(title)
        }.array()
        val records = listOf(header, text, jpeg)
        val pdb = ByteBuffer.allocate(78 + 8 * records.size).apply {
            position(60); put("BOOKMOBI".toByteArray())
            position(76); putShort(records.size.toShort())
            var offset = capacity()
            for (record in records) {
                putInt(offset); putInt(0)
                offset += record.size
            }
        }.array()
        return tmp(".mobi").apply { writeBytes(pdb + header + text + jpeg) }
    }

    @Test
    fun mobiChapterAndCoverRemainReadableDuringLruEviction() {
        val file = mobiFixture()
        val others = List(4) { mobiFixture() }
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertEquals("Fixture", MobiParser.meta(file).title)
            val chapter = MobiParser.chapters(file).single()
            assertEquals("Opening", chapter.title)
            assertTrue(MobiParser.content(file, chapter.url, null).contains("Chapter body"))
            assertContentEquals(jpeg, MobiParser.cover(file))
            assertContentEquals(jpeg, MobiParser.image(file, "recindex:1"))

            val retired = LocalBookCache.read(file, MobiReader()::readMobi) { book ->
                worker.submit { others.forEach { assertContentEquals(jpeg, MobiParser.cover(it)) } }
                    .get(5, TimeUnit.SECONDS)
                assertContentEquals(jpeg, book.getCover())
                val kf6 = book as KF6Book
                assertTrue(kf6.getSectionText(kf6.sections.first()).contains("Chapter body"))
                book
            }
            assertFailsWith<ClosedChannelException> { retired.getCover() }
            assertContentEquals(jpeg, MobiParser.cover(file))
        } finally {
            worker.shutdownNow()
            (others + file).forEach { LocalBookCache.evict(it); it.delete() }
        }
    }

    @Test
    fun parseUmd() {
        // 用 UMD 库自带的生成功能写一本书，再用解析器读出来
        val umd = UmdBook()
        umd.header.title = "测试 UMD"
        umd.header.author = "张三"
        umd.header.bookType = "玄幻"
        umd.chapters.addChapter("第一章 开始", "第一段正文。 第二段正文。")
        umd.chapters.addChapter("第二章 继续", "第二章的内容。")
        umd.cover = UmdCover(jpeg)
        val file = tmp(".umd")
        file.outputStream().use { umd.buildUmd(it) }

        assertTrue(UmdParser.looksLikeUmd(file))
        assertEquals("测试 UMD", UmdParser.meta(file).title)
        assertEquals("张三", UmdParser.meta(file).author)
        assertEquals(listOf("第一章 开始", "第二章 继续"), UmdParser.titles(file))
        assertEquals("第一段正文。\n第二段正文。", UmdParser.content(file, 0))
        assertEquals("第二章的内容。", UmdParser.content(file, 1))
        assertContentEquals(jpeg, UmdParser.cover(file))
        LocalBookCache.evict(file)

        // 不是 UMD
        val txt = tmp(".umd").apply { writeText("hello") }
        assertFalse(UmdParser.looksLikeUmd(txt))
        assertFalse(MobiParser.looksLikeMobi(txt))
        assertFalse(PdfParser.looksLikePdf(txt))
    }

    @Test
    fun pdfChapters() {
        // 与 App 相同：每 10 页一章，章名“分段_N”
        val chapters = PdfParser.chapters(25)
        assertEquals(listOf("分段_0", "分段_1", "分段_2"), chapters.map { it.title })
        assertEquals(listOf("pdf:0:10", "pdf:10:20", "pdf:20:25"), chapters.map { it.url })
        assertEquals(25, PdfParser.pagesOf(chapters.last().url))
        val content = PdfParser.content("pdf:20:25").split("\n")
        assertEquals(5, content.size)
        assertEquals("<img src=\"pdfpage:20,{\"style\":\"FULL\"}\">", content[0])
        assertFailsWith<Exception> { PdfParser.chapters(0) }
        assertFailsWith<Exception> { PdfParser.content("pdf:0:100") }
        assertTrue(PdfParser.looksLikePdf(tmp(".pdf").apply { writeText("%PDF-1.7\n...") }))
    }
}
