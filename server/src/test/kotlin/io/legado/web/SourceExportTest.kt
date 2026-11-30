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

class SourceExportTest {
    @Test
    fun exportSeparatesPrivateAndPublishedCopiesWithoutChangingExplicitSelection() {
        val dir = Files.createTempDirectory("source-export-").toFile()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                suspend fun postJson(path: String, body: Any, token: String? = null) =
                    client.post(path) {
                        if (token != null) bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(GSON.toJson(body))
                    }.also { assertEquals(HttpStatusCode.OK, it.status, path) }

                val admin = mapOf("username" to "export-admin", "password" to "test-password")
                val reader = mapOf("username" to "export-reader", "password" to "test-password")
                val token = JsonParser.parseString(postJson("/api/auth/register", admin).bodyAsText()).asJsonObject["token"].asString
                postJson("/api/admin/users", reader, token)
                val readerToken = JsonParser.parseString(postJson("/api/auth/login", reader).bodyAsText()).asJsonObject["token"].asString
                val url = "https://books.example.org"
                suspend fun save(name: String) = JsonParser.parseString(postJson("/api/sources", mapOf("source" to GSON.toJson(
                    mapOf("bookSourceUrl" to url, "bookSourceName" to name)
                )), token).bodyAsText()).asJsonObject["id"].asLong
                val privateId = save("Published name")
                val syncPath = "/api/sources/public-sync"
                val request = mapOf("ids" to listOf(privateId))
                val preview = JsonParser.parseString(postJson("$syncPath/preview", request, token).bodyAsText()).asJsonObject
                postJson(syncPath, request + ("revision" to preview["revision"].asString), token)
                assertEquals(privateId, save("Private name"))

                suspend fun exported(query: String, asUser: String = token): List<String> {
                    val response = client.get("/api/sources/export?$query") { bearerAuth(asUser) }
                    assertEquals(HttpStatusCode.OK, response.status)
                    return JsonParser.parseString(response.bodyAsText()).asJsonArray.map { it.asJsonObject["bookSourceName"].asString }
                }

                assertEquals(listOf("Private name"), exported("scope=private"))
                assertEquals(listOf("Published name"), exported("scope=public"))
                assertEquals(listOf("Private name"), exported("ids=$privateId"))
                assertEquals(listOf("Published name"), exported("", readerToken))
                assertEquals(emptyList(), exported("scope=private&ids=$privateId", readerToken))
                val invalid = client.get("/api/sources/export?scope=unknown") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, invalid.status)
            }
        } finally {
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
