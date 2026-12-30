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
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.MemoryEngineStore
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.GSON
import io.legado.web.db.Books
import io.legado.web.db.ChapterContents
import io.legado.web.db.Chapters
import io.legado.web.db.dbQuery
import io.legado.web.security.NetworkGuard
import io.legado.web.webview.ChallengeSolver
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaRequestStateConsistencyTest {

    @Test
    fun hlsPlaylistStripsInternalAndCrossSiteLoginHeadersAndSupportsInlinePlaylistOptions() {
        val dir = Files.createTempDirectory("media-header-state-").toFile()
        val seenHeaders = ConcurrentHashMap<String, Map<String, List<String>>>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = upstream.address.port
        val siteBase = "http://127.0.0.1:$port"
        val cdnBase = "http://localhost:$port"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val hostKey = "${it.requestHeaders.getFirst("Host")?.substringBefore(':')}:${it.requestURI.path}"
                seenHeaders[hostKey] = it.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.toList() }
                val body = when (it.requestURI.path) {
                    "/master.m3u8" -> """
                        #EXTM3U
                        #EXT-X-KEY:METHOD=AES-128,URI="$siteBase/same-site.key"
                        #EXTINF:1,
                        $cdnBase/cdn-segment.ts
                        #EXT-X-ENDLIST
                    """.trimIndent().toByteArray()
                    "/inline-seg.ts" -> "INLINE-SEG".toByteArray()
                    "/same-site.key" -> "SAME-SITE-KEY".toByteArray()
                    "/cdn-segment.ts" -> "CDN-SEG".toByteArray()
                    else -> "OK".toByteArray()
                }
                val contentType = if (it.requestURI.path.endsWith(".m3u8")) {
                    "application/vnd.apple.mpegurl"
                } else {
                    "video/mp2t"
                }
                it.responseHeaders.set("Content-Type", contentType)
                val head = it.requestMethod == "HEAD"
                it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                if (!head) it.responseBody.write(body)
            }
        }
        upstream.start()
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
                    assertEquals(HttpStatusCode.OK, response.status, path)
                    JsonParser.parseString(response.bodyAsText()).asJsonObject
                }
                val registered = json("/api/auth/register", mapOf("username" to "state-admin", "password" to "test-password"))
                token = registered["token"].asString
                val userId = registered["user"].asJsonObject["id"].asLong
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1,localhost"), HttpMethod.Put)

                val source = BookSource(
                    bookSourceUrl = siteBase,
                    bookSourceName = "MediaState",
                    enabledCookieJar = true,
                    header = """{"Referer":"$siteBase/player","user-agent":"SourcePlayer/2.0"}""",
                )
                json("/api/sources/import", mapOf("text" to GSON.toJson(listOf(source))))
                EngineContext.with(EngineContext(userId)) {
                    source.putLoginHeader("""{"Authorization":"Bearer secret-login","X-Account-Token":"acct-1"}""")
                }

                val inlineM3u8 = "#EXTM3U\n#EXTINF:1,\n$cdnBase/inline-seg.ts\n#EXT-X-ENDLIST\n"
                val inlineWithOptions = "data:application/vnd.apple.mpegurl;base64," +
                    Base64.getEncoder().encodeToString(inlineM3u8.toByteArray()) +
                    """,{"headers":{"Referer":"$siteBase/inline-ref","User-Agent":"InlinePlayer/3.0"}}"""

                val bookId = dbQuery {
                    val id = Books.insertAndGetId {
                        it[Books.userId] = userId
                        it[bookUrl] = "$siteBase/book"
                        it[origin] = siteBase
                        it[name] = "MediaState"
                        it[createdAt] = 0
                    }.value
                    listOf("$siteBase/master.m3u8", inlineWithOptions).forEachIndexed { index, target ->
                        val url = "$siteBase/chapter/$index"
                        Chapters.insert {
                            it[bookId] = id
                            it[Chapters.index] = index
                            it[Chapters.url] = url
                            it[title] = "Chapter $index"
                        }
                        ChapterContents.insert {
                            it[bookId] = id
                            it[ChapterContents.index] = index
                            it[chapterUrl] = url
                            it[content] = target
                            it[updatedAt] = 0
                        }
                    }
                    id
                }

                suspend fun info(index: Int) = client.get("/api/shelf/$bookId/audio/$index/info?ticket=1") {
                    bearerAuth(checkNotNull(token))
                }.let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    JsonParser.parseString(it.bodyAsText()).asJsonObject
                }

                // 1. Remote HLS playlist: same-site key keeps login headers; cross-site CDN drops login headers & CookieJar.
                val remoteInfo = info(0)
                assertTrue(remoteInfo["hls"].asBoolean)
                val masterText = client.get(remoteInfo["src"].asString).bodyAsText()
                val keyUrl = masterText.substringAfter("URI=\"").substringBefore('"')
                val segUrl = masterText.lineSequence().first { it.startsWith("/") }

                assertEquals("SAME-SITE-KEY", client.get(keyUrl).bodyAsText())
                assertEquals("CDN-SEG", client.get(segUrl).bodyAsText())

                val sameSiteHeaders = seenHeaders.getValue("127.0.0.1:/same-site.key")
                assertEquals(listOf("Bearer secret-login"), sameSiteHeaders["authorization"])
                assertEquals(listOf("acct-1"), sameSiteHeaders["x-account-token"])
                assertEquals(listOf("$siteBase/player"), sameSiteHeaders["referer"])
                assertEquals(listOf("SourcePlayer/2.0"), sameSiteHeaders["user-agent"])
                assertNull(sameSiteHeaders["cookiejar"])

                val crossSiteHeaders = seenHeaders.getValue("localhost:/cdn-segment.ts")
                assertNull(crossSiteHeaders["authorization"], "Cross-site CDN segment must not receive source login Authorization")
                assertNull(crossSiteHeaders["x-account-token"], "Cross-site CDN segment must not receive source login headers")
                assertNull(crossSiteHeaders["cookiejar"], "Internal CookieJar header must never be forwarded")
                assertEquals(listOf("$siteBase/player"), crossSiteHeaders["referer"])
                assertEquals(listOf("SourcePlayer/2.0"), crossSiteHeaders["user-agent"])

                // 2. Base64 inline M3U8 with appended ,{"headers":...} decodes cleanly and forwards custom Referer & UA.
                val inlineInfo = info(1)
                assertTrue(inlineInfo["hls"].asBoolean)
                val inlineText = client.get(inlineInfo["src"].asString).bodyAsText()
                val inlineSegUrl = inlineText.lineSequence().first { it.startsWith("/") }
                assertEquals("INLINE-SEG", client.get(inlineSegUrl).bodyAsText())

                val inlineSegHeaders = seenHeaders.getValue("localhost:/inline-seg.ts")
                assertEquals(listOf("$siteBase/inline-ref"), inlineSegHeaders["referer"])
                assertEquals(listOf("InlinePlayer/3.0"), inlineSegHeaders["user-agent"])
            }
        } finally {
            upstream.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun challengeUserAgentAppliesConsistentlyToHeadAndMediaGetWithoutAccountLeakOrDuplicateHeaders() = runBlocking {
        val seenByMethod = ConcurrentHashMap<String, List<String>>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val uas = it.requestHeaders["User-Agent"]?.toList().orEmpty()
                seenByMethod[it.requestMethod] = uas
                val body = "ok".toByteArray()
                val head = it.requestMethod == "HEAD"
                it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                if (!head) it.responseBody.write(body)
            }
        }
        upstream.start()
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        NetworkGuard.resetForTests()
        try {
            val source = BookSource(
                bookSourceUrl = base,
                bookSourceName = "ChallengeUA",
                header = """{"user-agent":"LowercaseSourceUA/1.0"}""",
            )
            EngineContext.with(EngineContext(1L)) {
                ChallengeSolver.saveUserAgent(base, "SolvedBrowserUA/159")
            }

            // User 1: HEAD and GET media requests both get the exact single solved browser UA (no duplicate UA headers).
            withContext(EngineContext(1L)) {
                AnalyzeUrl("$base/media.mp4", source = source).getHeadResponseAwait()?.close()
                AnalyzeUrl("$base/media.mp4", source = source).getResponseAwait().close()
            }
            assertEquals(listOf("SolvedBrowserUA/159"), seenByMethod["HEAD"])
            assertEquals(listOf("SolvedBrowserUA/159"), seenByMethod["GET"])

            // User 2: does NOT inherit User 1's ChallengeSolver UA; gets the book source's own UA cleanly.
            seenByMethod.clear()
            withContext(EngineContext(2L)) {
                AnalyzeUrl("$base/media.mp4", source = source).getResponseAwait().close()
            }
            assertEquals(listOf("LowercaseSourceUA/1.0"), seenByMethod["GET"])
        } finally {
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            upstream.stop(0)
        }
    }
}
