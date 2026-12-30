package io.legado.web

import com.google.gson.JsonParser
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.legado.web.security.NetworkGuard
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CorsCompatibilityTest {
    private val allowedOrigin = "http://127.0.0.1:32101"
    private val exportPath = "/api/backup/export"

    @Test
    fun allowsAppHeadersInPreflightForConfiguredOrigin() = withApp {
        val requestedHeaders = "authorization, content-type, x-client-id, x-backup-password"
        suspend fun preflight(origin: String, headers: String, path: String = exportPath) =
            client.options(path) {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.AccessControlRequestMethod, "GET")
                header(HttpHeaders.AccessControlRequestHeaders, headers)
            }

        val response = preflight(allowedOrigin, "$requestedHeaders, accept-language")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(allowedOrigin, response.headers[HttpHeaders.AccessControlAllowOrigin])
        assertTrue(response.headerNames(HttpHeaders.AccessControlAllowHeaders).containsAll(requestedHeaders.split(", ")))
        val openApi = preflight(allowedOrigin, "x-api-key", "/openapi/v1/shelf")
        assertEquals(HttpStatusCode.OK, openApi.status)
        assertTrue("x-api-key" in openApi.headerNames(HttpHeaders.AccessControlAllowHeaders))

        val unlistedOrigin = preflight("http://127.0.0.1:32102", requestedHeaders)
        assertEquals(HttpStatusCode.Forbidden, unlistedOrigin.status)
        assertNull(unlistedOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(HttpStatusCode.Forbidden, preflight(allowedOrigin, "x-unrecognized-header").status)
    }

    @Test
    fun exposesBackupFilenameAndPreservesSameOriginDownload() = withApp {
        val register = client.post("/api/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"cors-admin","password":"test-password"}""")
        }
        assertEquals(HttpStatusCode.OK, register.status)
        val token = JsonParser.parseString(register.bodyAsText()).asJsonObject["token"].asString

        suspend fun download(origin: String? = null) = client.get(exportPath) {
            bearerAuth(token)
            if (origin != null) header(HttpHeaders.Origin, origin)
        }.also { assertEquals(HttpStatusCode.OK, it.status) }

        val sameOrigin = download()
        val disposition = sameOrigin.headers[HttpHeaders.ContentDisposition].orEmpty()
        assertTrue(Regex("""attachment; filename=backup\d{4}-\d{2}-\d{2}\.zip""").matches(disposition), disposition)
        assertEquals("application/zip", sameOrigin.headers[HttpHeaders.ContentType])
        assertNull(sameOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertFalse("content-disposition" in sameOrigin.headerNames(HttpHeaders.AccessControlExposeHeaders))

        val crossOrigin = download(allowedOrigin)
        assertEquals(disposition, crossOrigin.headers[HttpHeaders.ContentDisposition])
        assertEquals(allowedOrigin, crossOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertTrue("content-disposition" in crossOrigin.headerNames(HttpHeaders.AccessControlExposeHeaders))
    }

    private fun HttpResponse.headerNames(name: String) = headers[name].orEmpty().split(',').map { it.trim().lowercase() }

    private fun withApp(test: suspend ApplicationTestBuilder.() -> Unit) {
        val dir = Files.createTempDirectory("cors-compat-").toFile()
        try {
            testApplication {
                environment {
                    config = MapApplicationConfig(
                        "legado.dataDir" to dir.absolutePath,
                        "legado.cors" to allowedOrigin,
                        "legado.captcha.disabled" to "true",
                    )
                }
                application { module() }
                test()
            }
        } finally {
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
