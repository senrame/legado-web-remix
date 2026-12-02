package io.legado.web

import com.google.gson.JsonParser
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.legado.web.security.NetworkGuard
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class RssImportRouteTest {
    @Test
    fun rejectsOversizedUploadAtTransportBoundary() = withRssAccount { token ->
        val response = client.post("/api/rss/import") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(ByteArray(16 * 1024 * 1024 + 1) { ' '.code.toByte() })
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun rejectsOversizedUploadWithoutContentLength() = withRssAccount { token ->
        val response = client.post("/api/rss/import") {
            bearerAuth(token)
            setBody(object : OutgoingContent.WriteChannelContent() {
                override val contentType = ContentType.Application.Json

                override suspend fun writeTo(channel: ByteWriteChannel) {
                    val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
                    repeat(16) { channel.writeFully(chunk) }
                    channel.writeFully(byteArrayOf(' '.code.toByte()))
                }
            })
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun importsUnicodeUsingTheDeclaredCharset() = withRssAccount { token ->
        val json = """{"sourceName":"订阅源","sourceUrl":"https://example.org/feed"}"""
        val response = client.post("/api/rss/import") {
            bearerAuth(token)
            contentType(ContentType.parse("application/json; charset=UTF-16LE"))
            setBody(json.toByteArray(Charsets.UTF_16LE))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val feeds = client.get("/api/rss") { bearerAuth(token) }
        assertEquals("订阅源", JsonParser.parseString(feeds.bodyAsText()).asJsonArray.single().asJsonObject["name"].asString)
    }

    private fun withRssAccount(block: suspend io.ktor.server.testing.ApplicationTestBuilder.(String) -> Unit) {
        val dir = Files.createTempDirectory("rss-import-route-").toFile()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                val register = client.post("/api/auth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"rss-import","password":"test-password"}""")
                }
                assertEquals(HttpStatusCode.OK, register.status)
                block(JsonParser.parseString(register.bodyAsText()).asJsonObject["token"].asString)
            }
        } finally {
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
