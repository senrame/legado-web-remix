package io.legado.web

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.AppSettings
import io.legado.web.security.NetworkGuard
import io.legado.web.service.ProxyService
import io.legado.web.service.ReplaceRuleService
import io.legado.web.service.SettingService
import io.legado.web.service.ShelfService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BoundedUrlResponsesTest {
    private val png = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png", it)
    }.toByteArray()
    private val pngBase64 = Base64.getEncoder().encodeToString(png)
    private val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"><rect width="1" height="1"/></svg>""".toByteArray()
    private val utf16Svg = svg.toString(Charsets.UTF_8).toByteArray(Charsets.UTF_16)

    @Test
    fun proxyReturnsImagesAndUsesTheFinalStatusAndCachePolicy() = withFixture { base, admin, _, _, _ ->
        suspend fun image(url: String, cover: Boolean = false, sourceId: Long? = null) = client.get("/api/proxy/image") {
            bearerAuth(admin)
            accept(ContentType.Image.Any)
            parameter("url", url)
            parameter("cover", cover)
            sourceId?.let { parameter("sourceId", it) }
        }

        val redirected = image("$base/redirect-image", cover = true)
        assertEquals(HttpStatusCode.OK, redirected.status)
        assertContentEquals(png, redirected.bodyAsBytes())
        assertEquals("image/png", redirected.headers[HttpHeaders.ContentType])
        assertTrue(redirected.headers[HttpHeaders.CacheControl].orEmpty().contains("max-age=50"))
        assertTrue(redirected.headers[HttpHeaders.CacheControl].orEmpty().contains("private"))
        assertEquals("nosniff", redirected.headers["X-Content-Type-Options"])

        val noStore = image("$base/svg")
        assertEquals(HttpStatusCode.OK, noStore.status)
        assertEquals("image/svg+xml", noStore.headers[HttpHeaders.ContentType])
        assertEquals("no-store", noStore.headers[HttpHeaders.CacheControl])
        assertTrue(noStore.headers["Content-Security-Policy"].orEmpty().startsWith("sandbox"))
        assertContentEquals(svg, noStore.bodyAsBytes())

        val inline = image("data:image/png;base64,$pngBase64")
        assertEquals(HttpStatusCode.OK, inline.status)
        assertContentEquals(png, inline.bodyAsBytes())
        assertTrue(inline.headers[HttpHeaders.CacheControl].orEmpty().contains("max-age=604800"))

        val sourceId = addCoverSource(base, admin)
        val cover = image("$base/cover", cover = true, sourceId = sourceId)
        assertEquals(HttpStatusCode.OK, cover.status)
        assertEquals("image/png", cover.headers[HttpHeaders.ContentType])
        assertContentEquals(png, cover.bodyAsBytes())

        val converted = image("$base/svg", cover = true, sourceId = sourceId)
        assertEquals(HttpStatusCode.OK, converted.status)
        assertEquals("image/png", converted.headers[HttpHeaders.ContentType])
        assertContentEquals(png, converted.bodyAsBytes())

        val svgDecoder = addCoverSource(base, admin, "svg-cover", utf16Svg)
        val decodedSvg = image("$base/utf16-svg", cover = true, sourceId = svgDecoder)
        assertEquals(HttpStatusCode.OK, decodedSvg.status)
        assertEquals("image/svg+xml; charset=UTF-16", decodedSvg.headers[HttpHeaders.ContentType])
        assertTrue(decodedSvg.headers["Content-Security-Policy"].orEmpty().startsWith("sandbox"))
        assertContentEquals(utf16Svg, decodedSvg.bodyAsBytes())

        for ((path, status) in listOf(
            "redirect-missing" to HttpStatusCode.NotFound,
            "unavailable" to HttpStatusCode.ServiceUnavailable,
            "empty" to HttpStatusCode.BadGateway,
            "partial" to HttpStatusCode.BadGateway,
            "text" to HttpStatusCode.BadGateway,
        )) {
            val failed = image("$base/$path")
            assertEquals(status, failed.status, path)
            assertEquals("no-store", failed.headers[HttpHeaders.CacheControl], path)
            assertNull(failed.headers[HttpHeaders.Location], path)
            assertTrue(failed.headers[HttpHeaders.ContentType].orEmpty().startsWith("application/json"), path)
        }
    }

    @Test
    fun privilegedUrlImportsCheckPermissionBeforeFetching() = withFixture { base, admin, reader, hits, _ ->
        val imports = mapOf(
            "/api/sources/import-preview" to "book",
            "/api/sources/import-url" to "book",
            "/api/rule-import/dict" to "dict",
            "/api/rss/import-tts-url" to "tts",
        )
        for ((route, fixture) in imports) {
            assertEquals(HttpStatusCode.Forbidden, json(route, mapOf("url" to "$base/$fixture"), reader).status, route)
        }
        assertEquals(0, hits.get())

        for ((route, fixture) in imports) {
            val response = json(route, mapOf("url" to " $base/$fixture "), admin)
            val payload = response.bodyAsText()
            assertEquals(HttpStatusCode.OK, response.status, "$route $payload")
            when (route) {
                "/api/sources/import-preview" -> assertEquals("书源", JsonParser.parseString(payload).asJsonArray.single().asJsonObject["name"].asString)
                "/api/sources/import-url", "/api/rss/import-tts-url" -> assertEquals(1, JsonParser.parseString(payload).asJsonObject["added"].asInt)
                else -> assertEquals(1, JsonParser.parseString(payload).asJsonObject["count"].asInt)
            }
        }
        assertEquals(imports.size, hits.get())
        assertEquals(HttpStatusCode.Forbidden, json("/api/tts/import", mapOf("name" to "Fixture", "url" to "$base/voice"), reader).status)
    }

    @Test
    fun ordinaryUsersCanImportPlainRssAndRulesWithTheSameContentChecksAsPaste() = withFixture { base, _, reader, hits, _ ->
        val account = client.get("/api/auth/me") { bearerAuth(reader) }
        assertEquals(HttpStatusCode.OK, account.status)
        assertEquals(false, JsonParser.parseString(account.bodyAsText()).asJsonObject["canAddSource"].asBoolean)

        val imports = mapOf(
            "/api/rss/import-url" to "rss",
            "/api/rule-import/txt-toc" to "toc",
            "/api/rule-import/replace" to "replace",
        )
        for ((route, fixture) in imports) {
            val response = json(route, mapOf("url" to " $base/$fixture "), reader)
            assertEquals(HttpStatusCode.OK, response.status, route)
            assertEquals(1, JsonParser.parseString(response.bodyAsText()).asJsonObject["count"].asInt, route)
        }
        assertEquals(imports.size, hits.get())
        val rss = client.get("/api/rss") { bearerAuth(reader) }
        assertEquals("订阅", JsonParser.parseString(rss.bodyAsText()).asJsonArray.single().asJsonObject["name"].asString)

        val rssWithRule = mapOf("sourceName" to "With selector", "sourceUrl" to "$base/feed", "ruleContent" to "p")
        val tocWithScript = mapOf("id" to 41, "name" to "Fixture", "rule" to "^Chapter", "replacement" to "result")
        assertEquals(HttpStatusCode.Forbidden, json("/api/rss/import-url", mapOf("url" to "$base/rss-rule"), reader).status)
        assertEquals(HttpStatusCode.Forbidden, json("/api/rule-import/txt-toc", mapOf("url" to "$base/toc-script"), reader).status)
        assertEquals(imports.size + 2, hits.get())
        assertEquals(HttpStatusCode.Forbidden, json("/api/rss/import", rssWithRule, reader).status)
        assertEquals(HttpStatusCode.Forbidden, json("/api/txt-toc-rules/import", tocWithScript, reader).status)
        assertEquals(HttpStatusCode.OK, json("/api/rss/import", rssWithRule - "ruleContent", reader).status)
        assertEquals(HttpStatusCode.OK, json("/api/txt-toc-rules/import", tocWithScript - "replacement", reader).status)
        val replace = listOf(mapOf("name" to "Pasted", "pattern" to "old", "replacement" to "new"))
        assertEquals(HttpStatusCode.OK, json("/api/replace-rules/import", replace, reader).status)
    }

    @Test
    fun tinyLimitsApplyToDeclaredChunkedAndDecompressedBodies() = withFixture { base, admin, _, _, config ->
        val settings = SettingService()
        val sources = SourceService(settings, UserService(settings))
        val shelf = ShelfService(sources, ReplaceRuleService(), AppSettings.from(config))
        val user = UserPrincipal(1, "fixture-admin", "admin")

        suspend fun image(path: String, limit: Int, sourceId: Long? = null) = ProxyService(sources, shelf, limit)
            .image(user, path, sourceId, null, null, cover = true)

        assertContentEquals(png, image("$base/png", png.size).bytes)
        assertFailsWith<IOException> { image("$base/png", png.size - 1) }
        assertFailsWith<IOException> { image("$base/chunked-png", png.size - 1) }
        assertFailsWith<BadRequestException> { image("data:image/png;base64,$pngBase64", png.size - 1) }
        val sourceId = addCoverSource(base, admin)
        assertEquals("图片过大", assertFailsWith<IOException> { image("$base/cover", png.size - 1, sourceId) }.message)

        val text = """{"name":"fixture"}"""
        assertEquals(text, sources.fetchText("$base/text", text.length))
        assertEquals(text, sources.fetchText("$base/gzip-text", text.length))
        for (path in listOf("text", "chunked-text", "gzip-text")) {
            assertEquals("下载内容过大", assertFailsWith<BadRequestException> {
                sources.fetchText("$base/$path", text.length - 1)
            }.message)
        }
        assertEquals("下载失败: HTTP 404", assertFailsWith<BadRequestException> { sources.fetchText("$base/missing", 1) }.message)
        assertEquals("下载内容为空", assertFailsWith<BadRequestException> { sources.fetchText("$base/empty", 1) }.message)
    }

    private fun withFixture(block: suspend ApplicationTestBuilder.(String, String, String, AtomicInteger, MapApplicationConfig) -> Unit) {
        val dir = Files.createTempDirectory("bounded-url-responses-").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val hits = AtomicInteger()
        val text = """{"name":"fixture"}""".toByteArray()
        server.createContext("/") { exchange ->
            exchange.use {
                hits.incrementAndGet()
                when (it.requestURI.path) {
                    "/redirect-image", "/redirect-missing" -> {
                        it.responseHeaders.set("Location", if (it.requestURI.path == "/redirect-image") "/png" else "/missing")
                        it.sendResponseHeaders(302, -1)
                    }
                    "/png", "/chunked-png" -> {
                        it.responseHeaders.set("Cache-Control", "public, max-age=60")
                        it.responseHeaders.set("Age", "10")
                        it.reply(png, "application/octet-stream", chunked = it.requestURI.path == "/chunked-png")
                    }
                    "/svg" -> {
                        it.responseHeaders.set("Cache-Control", "no-store")
                        it.reply(svg, "image/svg+xml")
                    }
                    "/cover" -> it.reply("Cover".toByteArray(), "application/octet-stream")
                    "/utf16-svg" -> it.reply(utf16Svg, "image/svg+xml; charset=UTF-16")
                    "/empty" -> it.sendResponseHeaders(204, -1)
                    "/partial" -> {
                        it.responseHeaders.set("Content-Range", "bytes 0-7/${png.size}")
                        it.reply(png.copyOf(8), "image/png", 206)
                    }
                    "/missing" -> it.reply("Missing".toByteArray(), "text/plain", 404)
                    "/unavailable" -> it.reply("Unavailable".toByteArray(), "text/plain", 503)
                    "/text", "/chunked-text" -> it.reply(text, "application/json", chunked = it.requestURI.path == "/chunked-text")
                    "/gzip-text" -> {
                        val compressed = ByteArrayOutputStream()
                        GZIPOutputStream(compressed).use { gzip -> gzip.write(text) }
                        it.responseHeaders.set("Content-Encoding", "gzip")
                        it.reply(compressed.toByteArray(), "application/json")
                    }
                    "/book" -> it.reply("""{"bookSourceName":"书源","bookSourceUrl":"$base/books"}""".toByteArray(Charsets.UTF_16LE), "application/json; charset=UTF-16LE")
                    "/rss" -> it.reply("""{"sourceName":"订阅","sourceUrl":"$base/feed"}""".toByteArray(charset("GBK")), "application/json; charset=GBK")
                    "/rss-rule" -> it.reply("""{"sourceName":"With selector","sourceUrl":"$base/feed","ruleContent":"p"}""".toByteArray(), "application/json")
                    "/dict" -> it.reply("""{"name":"Fixture","urlRule":"$base/dictionary"}""".toByteArray(), "application/json")
                    "/toc" -> it.reply("""{"id":41,"name":"Fixture","rule":"^Chapter"}""".toByteArray(), "application/json")
                    "/toc-script" -> it.reply("""{"id":41,"name":"Fixture","rule":"^Chapter","replacement":"result"}""".toByteArray(), "application/json")
                    "/replace" -> it.reply("""[{"name":"Fixture","pattern":"draft","replacement":"final"}]""".toByteArray(), "application/json")
                    "/tts" -> it.reply("""{"name":"Fixture","url":"$base/voice"}""".toByteArray(), "application/json")
                    else -> it.sendResponseHeaders(404, -1)
                }
            }
        }
        server.start()
        try {
            testApplication {
                val config = MapApplicationConfig("legado.dataDir" to dir.absolutePath)
                environment { this.config = config }
                application { module() }
                val adminAccount = mapOf("username" to "fixture-admin", "password" to "test-password")
                val readerAccount = mapOf("username" to "fixture-reader", "password" to "test-password")
                val admin = token("/api/auth/register", adminAccount)
                assertEquals(HttpStatusCode.OK, json("/api/admin/users", readerAccount, admin).status)
                val reader = token("/api/auth/login", readerAccount)
                assertEquals(HttpStatusCode.OK, json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), admin, HttpMethod.Put).status)
                block(base, admin, reader, hits, config)
            }
        } finally {
            server.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    private fun HttpExchange.reply(bytes: ByteArray, type: String, status: Int = 200, chunked: Boolean = false) {
        responseHeaders.set("Content-Type", type)
        sendResponseHeaders(status, if (chunked) 0 else bytes.size.toLong())
        responseBody.write(bytes)
    }

    private suspend fun ApplicationTestBuilder.addCoverSource(base: String, token: String, name: String = "covers", bytes: ByteArray = png): Long {
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val source = GSON.toJson(mapOf(
            "bookSourceName" to "Fixture $name",
            "bookSourceUrl" to "$base/$name",
            "coverDecodeJs" to "java.base64DecodeToByteArray('$encoded')",
        ))
        val response = json("/api/sources", mapOf("source" to source), token)
        assertEquals(HttpStatusCode.OK, response.status)
        return JsonParser.parseString(response.bodyAsText()).asJsonObject["id"].asLong
    }

    private suspend fun ApplicationTestBuilder.token(path: String, account: Map<String, String>): String {
        val response = json(path, account)
        assertEquals(HttpStatusCode.OK, response.status)
        return JsonParser.parseString(response.bodyAsText()).asJsonObject["token"].asString
    }

    private suspend fun ApplicationTestBuilder.json(path: String, payload: Any, token: String? = null, method: HttpMethod = HttpMethod.Post) =
        client.request(path) {
            this.method = method
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(GSON.toJson(payload))
        }
}
