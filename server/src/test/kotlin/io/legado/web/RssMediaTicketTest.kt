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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RssMediaTicketTest {
    @Test
    fun legacyTargetAndDynamicHlsDetectionSupportQueryParamStreams() {
        val base = "https://feed.example/article/1".toHttpUrl()
        val dynamicHls = io.legado.web.service.RssVideo.legacyTarget(
            base,
            "https://media.example/api/resource-pool/m3u8/decode/by/path?path=drama%2Fep1%2Findex.m3u8",
        )
        assertNotNull(dynamicHls)
        assertTrue(io.legado.web.service.RssVideo.looksLikeHlsUrl(dynamicHls))

        val noTrailingM3u8 = io.legado.web.service.RssVideo.legacyTarget(base, "https://media.example/media/m3u8?id=42")
        assertNotNull(noTrailingM3u8)
        assertTrue(io.legado.web.service.RssVideo.looksLikeHlsUrl(noTrailingM3u8))

        val hlsSegmentPath = io.legado.web.service.RssVideo.legacyTarget(base, "https://media.example/api/hls?token=abc")
        assertNotNull(hlsSegmentPath)
        assertTrue(io.legado.web.service.RssVideo.looksLikeHlsUrl(hlsSegmentPath))

        val extensionless = io.legado.web.service.RssVideo.legacyTarget(base, "https://media.example/play?id=123")
        assertNotNull(extensionless)
        assertFalse(io.legado.web.service.RssVideo.looksLikeHlsUrl(extensionless))

        // Security boundaries remain enforced: http, credentials, scripts, and Legado urlOptions rejected.
        assertNull(io.legado.web.service.RssVideo.legacyTarget(base, "http://media.example/play.m3u8"))
        assertNull(io.legado.web.service.RssVideo.legacyTarget(base, "https://user:pass@media.example/play.m3u8"))
        assertNull(io.legado.web.service.RssVideo.legacyTarget(base, "https://media.example/play.m3u8,<js>1</js>"))
        assertNull(io.legado.web.service.RssVideo.legacyTarget(base, "https://media.example/play.m3u8,{\"headers\":{}}"))
    }

    @Test
    fun resolveResultParserAndScriptPlayerDetectionAndSafeHeadersWork() {
        val parsed = io.legado.web.webview.RssPlayerBrowser.parseResolveResult(
            """{"url":"https://cdn.example/live.m3u8","hls":true,"episodes":3,"episodeLabels":["第1集","第2集","第3集"],"routes":["线路1","线路2"],"route":2,"seasons":["第1季","第2季"],"season":1}""",
        )
        assertNotNull(parsed)
        assertEquals("https://cdn.example/live.m3u8", parsed.url)
        assertEquals(3, parsed.episodes)
        assertTrue(parsed.hlsHint)
        assertEquals(listOf("第1集", "第2集", "第3集"), parsed.episodeLabels)
        assertEquals(listOf("线路1", "线路2"), parsed.routes)
        assertEquals(2, parsed.route)
        assertEquals(listOf("第1季", "第2季"), parsed.seasons)
        assertEquals(1, parsed.season)

        val unavailable = io.legado.web.webview.RssPlayerBrowser.parseResolveResult(
            """{"url":"","hls":false,"episodes":1,"episodeLabels":[],"routes":[],"route":1,"seasons":[],"season":1,"message":"该片源暂无可播放线路"}""",
        )
        assertNotNull(unavailable)
        assertEquals("", unavailable.url)
        assertEquals("该片源暂无可播放线路", unavailable.message)

        assertTrue(io.legado.web.webview.RssPlayerBrowser.isShimmedPlayerScript("https://cdn.example/npm/hls.js@1.5/dist/hls.min.js"))
        assertTrue(io.legado.web.webview.RssPlayerBrowser.isShimmedPlayerScript("https://cdn.example/artplayer.js?v=1"))
        assertFalse(io.legado.web.webview.RssPlayerBrowser.isShimmedPlayerScript("https://cdn.example/app.js"))

        // Dynamic script players without initial <video> tag (e.g. Artplayer / createElement('video')) are detected when enableJs=true.
        val dynamicHtml = """<div id="player"></div><script>new Artplayer({container:'#player',url:'https://cdn.example/a.m3u8'});</script>"""
        val dynamicDoc = org.jsoup.Jsoup.parseBodyFragment(dynamicHtml)
        assertTrue(io.legado.web.service.RssVideo.hasScriptPlayer(dynamicHtml, dynamicDoc, enableJs = true))
        assertFalse(io.legado.web.service.RssVideo.hasScriptPlayer(dynamicHtml, dynamicDoc, enableJs = false))
        assertEquals(
            io.legado.web.service.RssVideoHint.CANDIDATE,
            io.legado.web.service.RssVideo.articleHint(null, dynamicHtml, dynamicDoc, enableJs = true),
        )

        // Safe media headers supply browser UA and valid HTTPS Referer while never forwarding Cookie or Authorization.
        val rssSource = io.legado.app.data.entities.RssSource(
            sourceUrl = "https://feed.example",
            sourceName = "Test",
            header = """{"User-Agent":"CustomUA/1.0","Referer":"https://feed.example/play","Cookie":"sid=secret","Authorization":"Bearer secret"}""",
        )
        val headers = io.legado.web.service.RssVideo.safeMediaHeaders(rssSource)
        assertEquals("CustomUA/1.0", headers["User-Agent"])
        assertEquals("https://feed.example/play", headers["Referer"])
        assertFalse(headers.containsKey("Cookie"))
        assertFalse(headers.containsKey("Authorization"))
        val defaultHeaders = io.legado.web.service.RssVideo.safeMediaHeaders(
            io.legado.app.data.entities.RssSource(sourceUrl = "https://feed.example", sourceName = "Default"),
        )
        assertTrue(defaultHeaders["User-Agent"].orEmpty().contains("Mozilla/5.0"))
    }

    @Test
    fun emptySourceGetResultIsFalsyInRhinoFallbackExpressions() {
        io.legado.app.help.engine.Engine.store = io.legado.app.help.engine.MemoryEngineStore()
        val source = io.legado.app.data.entities.RssSource(
            sourceUrl = "https://fallback.example",
            sourceName = "Fallback",
        )
        val resolved = source.evalJS("source.get('missing_host') || 'https://fallback.example'")
        assertEquals("https://fallback.example", resolved?.toString())
        source.put("missing_host", "https://custom.example")
        val custom = source.evalJS("source.get('missing_host') || 'https://fallback.example'")
        assertEquals("https://custom.example", custom?.toString())
    }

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
