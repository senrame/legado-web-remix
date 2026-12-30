package io.legado.web

import com.google.gson.JsonParser
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.legado.web.local.EpubParser
import io.legado.web.local.LocalBookException
import io.legado.web.security.NetworkGuard
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LocalBookImportLimitsTest {
    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().use { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        out.toByteArray()
    }

    @Test
    fun importsAndReadsLocalBooksWithinConfiguredLimits() {
        val dir = Files.createTempDirectory("local-book-import-").toFile()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                val register = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"local-reader","password":"test-password"}""")
                }
                assertEquals(HttpStatusCode.OK, register.status)
                val token = JsonParser.parseString(register.bodyAsText()).asJsonObject["token"].asString
                suspend fun setQuota(mib: Int) {
                    val settings = client.put("/api/admin/settings") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody("""{"localBookMaxMb":"1","localBookQuotaMb":"$mib","updateCheckEnabled":"false"}""")
                    }
                    assertEquals(HttpStatusCode.OK, settings.status)
                }
                setQuota(1)

                suspend fun upload(name: String, bytes: ByteArray) = client.post("/api/shelf/local?name=$name") {
                    bearerAuth(token)
                    header(HttpHeaders.AcceptLanguage, "en")
                    contentType(ContentType.Application.OctetStream)
                    setBody(bytes)
                }
                suspend fun assertRead(id: Long, expected: String) {
                    val response = client.get("/api/shelf/$id/content/0") { bearerAuth(token) }
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertTrue(expected in JsonParser.parseString(response.bodyAsText()).asJsonObject["content"].asString)
                }
                fun storedFiles() = dir.resolve("local_books").walkTopDown().filter { it.isFile }.map { it.name }.toSet()

                val oversized = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() }
                assertEquals(HttpStatusCode.BadRequest, upload("long.txt", oversized).status)
                val streamed = client.post("/api/shelf/local?name=streamed.txt") {
                    bearerAuth(token)
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentType = ContentType.Application.OctetStream
                        override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeFully(oversized)
                    })
                }
                assertEquals(HttpStatusCode.BadRequest, streamed.status)

                val passage = "这是一本普通小说，讲述旅途中的故事。"
                val expands = ("\uFEFF" + "$passage\r\n".repeat(20_000)).toByteArray(Charsets.UTF_16LE)
                assertTrue(expands.size < 1024 * 1024)
                val quotaRejected = upload("expands.txt", expands)
                assertEquals(HttpStatusCode.BadRequest, quotaRejected.status)
                assertTrue("Not enough space" in quotaRejected.bodyAsText())
                assertEquals(HttpStatusCode.BadRequest, upload("blank.txt", " \t\r\n".toByteArray()).status)
                assertTrue(storedFiles().isEmpty())

                val story = "一段普通的小说正文。\r\n".repeat(250).toByteArray(charset("GBK"))
                val archive = upload("stories.zip", zip("long.txt" to oversized, "story.txt" to story))
                assertEquals(HttpStatusCode.OK, archive.status)
                val imported = JsonParser.parseString(archive.bodyAsText()).asJsonObject
                assertEquals("long.txt", imported["skipped"].asJsonArray.single().asJsonObject["name"].asString)
                val txt = imported["books"].asJsonArray.single().asJsonObject["id"].asLong
                assertRead(txt, "一段普通的小说正文。")
                val refresh = client.post("/api/shelf/$txt/refresh") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, refresh.status)
                assertRead(txt, "一段普通的小说正文。")

                val epub = upload("garden.epub", zip(
                    "mimetype" to "application/epub+zip".toByteArray(),
                    "content.opf" to """<package><metadata><title>Garden</title></metadata><manifest>
                        <item id="a" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
                        <spine><itemref idref="a"/></spine></package>""".toByteArray(),
                    "chapter.xhtml" to "<html><body><h1>Morning</h1><p>The garden was quiet.</p></body></html>".toByteArray(),
                ))
                assertEquals(HttpStatusCode.OK, epub.status)
                assertRead(JsonParser.parseString(epub.bodyAsText()).asJsonObject["id"].asLong, "The garden was quiet.")
                assertEquals(2, storedFiles().size)

                setQuota(2)
                val expanded = upload("expands.txt", expands)
                assertEquals(HttpStatusCode.OK, expanded.status)
                assertRead(JsonParser.parseString(expanded.bodyAsText()).asJsonObject["id"].asLong, passage)
                assertTrue(dir.resolve("local_books").walkTopDown().any { it.isFile && it.length() > 1024 * 1024 })
            }
        } finally {
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsEpubWithTooManyEntriesDuringPreflight() {
        val file = Files.createTempFile("local-book-entry-count-", ".epub").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("mimetype"))
                zip.write("application/epub+zip".toByteArray())
                zip.closeEntry()
                repeat(20_000) { index ->
                    zip.putNextEntry(ZipEntry("notes/$index/"))
                    zip.closeEntry()
                }
            }
            assertTrue(EpubParser.looksLikeEpub(file))
            assertEquals("EPUB 中的文件过多", assertFailsWith<LocalBookException> { EpubParser(file).close() }.message)
        } finally {
            assertTrue(file.delete())
        }
    }
}
