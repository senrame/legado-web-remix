package io.legado.web

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.legado.web.security.NetworkGuard
import io.legado.web.service.SettingService
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthCompatibilityTest {
    @Test
    fun closedBootstrapAndTrustedProxyLoginThroughHttpRoutes() = runBlocking {
        val dir = Files.createTempDirectory("auth-compat-").toFile()
        val environment = applicationEnvironment {
            config = MapApplicationConfig(
                "legado.dataDir" to dir.absolutePath,
                "legado.auth.trustedProxies" to "127.0.0.1",
            )
        }
        val app = embeddedServer(Netty, environment = environment, configure = {
            connector {
                host = "127.0.0.1"
                port = 0
            }
        }) {
            module()
            // Seed the setting before the first auth request, as on a closed installation with no users.
            SettingService().update(mapOf(SettingService.REGISTRATION_MODE to "closed"))
        }
        try {
            app.start()
            val backend = app.engine.resolvedConnectors().single().port
            client("127.0.0.1").use { direct ->
                val config = direct.send(request(backend, "/api/auth/config")).json(200)
                assertEquals("closed", config["registrationMode"].asString)
                assertFalse(config["hasUsers"].asBoolean)
                val registration = direct.send(request(backend, "/api/auth/register", credentials)).json(200)
                assertEquals("admin", registration["user"].asJsonObject["role"].asString)
                val token = registration["token"].asString
                val me = direct.send(request(backend, "/api/auth/me", token = token)).json(200)
                assertEquals("auth-admin", me["user"].asJsonObject["username"].asString)
                val after = direct.send(request(backend, "/api/auth/config")).json(200)
                assertTrue(after["hasUsers"].asBoolean)
                direct.send(request(backend, "/api/auth/register", credentials.replace("auth-admin", "closed-user"))).json(403)

                val limits = """{"loginMaxFails":"1","loginIpMaxFails":"0","loginLockSeconds":"60"}"""
                direct.send(request(backend, "/api/admin/settings", limits, token, "PUT")).json(200)
                val settings = direct.send(request(backend, "/api/admin/settings", token = token)).json(200)
                assertEquals("1", settings["loginMaxFails"].asString)
                assertEquals("closed", settings["registrationMode"].asString)

                val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                proxy.createContext("/api/auth/login") { exchange ->
                    exchange.use {
                        val login = request(backend, it.requestURI.path, it.requestBody.bufferedReader().readText())
                            .header("X-Forwarded-For", it.remoteAddress.address.hostAddress)
                        val response = direct.send(login)
                        val body = response.body().toByteArray(Charsets.UTF_8)
                        it.sendResponseHeaders(response.statusCode(), body.size.toLong())
                        it.responseBody.write(body)
                    }
                }
                proxy.start()
                try {
                    val port = proxy.address.port
                    val login = request(port, "/api/auth/login", credentials)
                    client("127.0.0.2").use { first ->
                        first.send(login).json(200)
                        first.send(request(port, "/api/auth/login", credentials.replace("fixture-password", "mistyped-password")))
                            .json(400)
                        first.send(login).json(429)
                    }
                    client("127.0.0.3").use { second ->
                        val response = second.send(login).json(200)
                        assertEquals("admin", response["user"].asJsonObject["role"].asString)
                    }
                } finally {
                    proxy.stop(0)
                }
            }
        } finally {
            app.stop(0, 5_000)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    private val credentials = """{"username":"auth-admin","password":"fixture-password"}"""

    private fun client(address: String) = HttpClient.newBuilder()
        .localAddress(InetAddress.getByName(address))
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    private fun request(port: Int, path: String, body: String? = null, token: String? = null, method: String = "POST") =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).apply {
            timeout(Duration.ofSeconds(10))
            token?.let { header("Authorization", "Bearer $it") }
            if (body != null) header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
        }

    private fun HttpClient.send(request: HttpRequest.Builder) = send(request.build(), HttpResponse.BodyHandlers.ofString())

    private fun HttpResponse<String>.json(status: Int): JsonObject {
        assertEquals(status, statusCode(), "${request().method()} ${request().uri().path}: ${body()}")
        return JsonParser.parseString(body()).asJsonObject
    }
}
