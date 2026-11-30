package io.legado.web

import com.google.gson.JsonParser
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.legado.app.utils.GSON
import io.legado.web.security.NetworkGuard
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class PublicSourceRemovalTest {
    @Test
    fun onlyAdminCanRemovePublishedCopiesAndMixedRequestsMakeNoChanges() {
        val dir = Files.createTempDirectory("public-source-removal-").toFile()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                suspend fun postJson(path: String, body: Any, token: String? = null) = client.post(path) {
                    if (token != null) bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(body))
                }
                suspend fun auth(path: String, credentials: Map<String, String>): String {
                    val response = postJson(path, credentials)
                    assertEquals(HttpStatusCode.OK, response.status)
                    return JsonParser.parseString(response.bodyAsText()).asJsonObject["token"].asString
                }

                val admin = auth("/api/auth/register", mapOf("username" to "public-admin", "password" to "test-password"))
                val readerCredentials = mapOf("username" to "public-reader", "password" to "test-password")
                assertEquals(HttpStatusCode.OK, postJson("/api/admin/users", readerCredentials, admin).status)
                val reader = auth("/api/auth/login", readerCredentials)
                val privateIds = (1..3).map { n ->
                    val source = GSON.toJson(mapOf("bookSourceUrl" to "https://books.example.org/$n", "bookSourceName" to "Source $n"))
                    val response = postJson("/api/sources", mapOf("source" to source), admin)
                    assertEquals(HttpStatusCode.OK, response.status)
                    JsonParser.parseString(response.bodyAsText()).asJsonObject["id"].asLong
                }
                suspend fun preview() = JsonParser.parseString(
                    postJson("/api/sources/public-sync/preview", mapOf("ids" to privateIds), admin).bodyAsText()
                ).asJsonObject["revision"].asString
                suspend fun sync(revision: String) = postJson("/api/sources/public-sync", mapOf("ids" to privateIds, "revision" to revision), admin)
                assertEquals(HttpStatusCode.OK, sync(preview()).status)

                suspend fun ids(token: String): List<Long> {
                    val response = client.get("/api/sources") { bearerAuth(token) }
                    assertEquals(HttpStatusCode.OK, response.status)
                    return JsonParser.parseString(response.bodyAsText()).asJsonArray.map { it.asJsonObject["id"].asLong }
                }
                val published = ids(reader)
                assertEquals(3, published.size)
                suspend fun remove(token: String, ids: List<Long>) = postJson("/api/sources/public/remove", mapOf("ids" to ids), token).status

                assertEquals(HttpStatusCode.Forbidden, remove(reader, published))
                assertEquals(HttpStatusCode.BadRequest, remove(admin, listOf(published[0], privateIds[0])))
                assertEquals(published, ids(reader))
                val oldRevision = preview()
                assertEquals(HttpStatusCode.OK, remove(admin, published.take(2)))
                assertEquals(privateIds, ids(admin))
                assertEquals(published.drop(2), ids(reader))
                assertEquals(HttpStatusCode.BadRequest, sync(oldRevision).status)
            }
        } finally {
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
