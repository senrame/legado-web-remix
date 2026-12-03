package io.legado.web

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.legado.app.utils.GSON
import io.legado.web.security.NetworkGuard
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RssMediaTicketTest {
    @Test
    fun playbackUrlWithoutLoginOnlyOpensItsSignedResourceAndExpiresOnPasswordChange() {
        val dir = Files.createTempDirectory("rss-media-ticket-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            exchange.use {
                val body = when (it.requestURI.path) {
                    "/article" -> """<video src="https://127.0.0.2/video.mp4"></video>"""
                    else -> "<rss><channel><item><title>Video</title><link>$base/article</link></item></channel></rss>"
                }.toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                var token: String? = null
                suspend fun json(path: String, body: Any, method: HttpMethod = HttpMethod.Post) = client.request(path) {
                    this.method = method
                    token?.let { bearerAuth(it) }
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(body))
                }.let { response ->
                    val payload = response.bodyAsText()
                    assertEquals(HttpStatusCode.OK, response.status, path)
                    JsonParser.parseString(payload)
                }
                token = json("/api/auth/register", mapOf("username" to "media-admin", "password" to "test-password"))
                    .asJsonObject["token"].asString
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), HttpMethod.Put)
                json("/api/rss/import", mapOf("sourceName" to "Video", "sourceUrl" to "$base/feed", "ruleContent" to "@js:result"))
                val sources = client.get("/api/rss") { bearerAuth(checkNotNull(token)) }
                val id = JsonParser.parseString(sources.bodyAsText()).asJsonArray.single().asJsonObject["id"].asLong
                val article = json("/api/rss/$id/page", emptyMap<String, String>()).asJsonObject["articles"]
                    .asJsonArray.single().asJsonObject
                val selection = mapOf("url" to article["link"].asString, "access" to article["access"].asString)
                val src = json("/api/rss/$id/video", selection).asJsonObject["src"].asString
                val proxyUrl = "http://localhost$src".toHttpUrl()
                assertEquals("/api/rss/$id/media", proxyUrl.encodedPath)
                assertFalse(src.contains(checkNotNull(token)))
                assertEquals(null, proxyUrl.queryParameter("token"))

                // A valid ticket reaches the network guard; a tampered one stops before the upstream request.
                assertEquals(HttpStatusCode.BadGateway, client.get(src).status)
                val modified = proxyUrl.newBuilder().setQueryParameter("u", "https://127.0.0.2/other.mp4").build()
                assertEquals(HttpStatusCode.Forbidden, client.get("${modified.encodedPath}?${modified.encodedQuery}").status)
                assertFalse(client.get("/api/auth/me?${proxyUrl.encodedQuery}").status.isSuccess())
                val legacy = client.get("/api/rss/$id/video?token=$token&${proxyUrl.encodedQuery}")
                assertEquals(HttpStatusCode.NotFound, legacy.status)

                json("/api/auth/password", mapOf("oldPassword" to "test-password", "newPassword" to "new-test-password"))
                assertEquals(HttpStatusCode.Forbidden, client.get(src).status)
            }
        } finally {
            server.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
