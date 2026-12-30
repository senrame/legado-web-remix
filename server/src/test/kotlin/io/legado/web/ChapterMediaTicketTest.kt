package io.legado.web

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.legado.app.utils.GSON
import io.legado.web.db.Books
import io.legado.web.db.ChapterContents
import io.legado.web.db.Chapters
import io.legado.web.db.dbQuery
import io.legado.web.security.NetworkGuard
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChapterMediaTicketTest {
    @Test
    fun signedChapterAndHlsChildrenPlayWithoutLoginAndLegacyRouteIsGone() {
        val dir = Files.createTempDirectory("chapter-media-ticket-").toFile()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val redirect = when (it.requestURI.path) {
                    "/alias.m3u8" -> "/track.mp4"
                    "/hls-alias.m3u8", "/get-only.m3u8" -> "/master.m3u8"
                    else -> null
                }
                if (it.requestMethod == "HEAD" && it.requestURI.path == "/get-only.m3u8") {
                    it.sendResponseHeaders(405, -1)
                    return@use
                }
                if (redirect != null) {
                    it.responseHeaders.set("Location", redirect)
                    it.sendResponseHeaders(302, -1)
                    return@use
                }
                val playlist = when (it.requestURI.path) {
                    "/master.m3u8" -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000\nchild.m3u8\n"
                    "/playlist" -> if (it.requestURI.query == "id=1" && it.requestHeaders.getFirst("X-Playback") == "enabled") {
                        "#EXTM3U\n#EXTINF:1,\ntrack.mp4\n#EXT-X-ENDLIST\n"
                    } else null
                    "/child.m3u8" -> "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n#EXTINF:1,\ntrack.mp4\n#EXT-X-ENDLIST\n"
                    else -> null
                }
                val range = playlist == null && it.requestHeaders.getFirst("Range") == "bytes=2-4"
                val body = (playlist ?: if (range) "234" else "0123456789").toByteArray()
                it.responseHeaders.set("Content-Type", if (playlist != null) "application/vnd.apple.mpegurl" else "video/mp4")
                if (range) it.responseHeaders.set("Content-Range", "bytes 2-4/10")
                val head = it.requestMethod == "HEAD"
                it.sendResponseHeaders(if (range) 206 else 200, if (head) -1 else body.size.toLong())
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
                val registered = json("/api/auth/register", mapOf("username" to "media-admin", "password" to "test-password"))
                token = registered["token"].asString
                val userId = registered["user"].asJsonObject["id"].asLong
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), HttpMethod.Put)
                val source = mapOf("bookSourceUrl" to base, "bookSourceName" to "Media")
                json("/api/sources/import", mapOf("text" to GSON.toJson(listOf(source))))
                val bookId = dbQuery {
                    val id = Books.insertAndGetId {
                        it[Books.userId] = userId
                        it[bookUrl] = "$base/book"
                        it[origin] = base
                        it[name] = "Media"
                        it[createdAt] = 0
                    }.value
                    val targets = listOf(
                        "hls-alias.m3u8", "track.mp4", "alias.m3u8", "get-only.m3u8",
                        """playlist?id=1,{"headers":{"X-Playback":"enabled"}}""",
                    )
                    for ((index, target) in targets.withIndex()) {
                        val url = "$base/chapter/$index"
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
                            it[content] = "$base/$target"
                            it[updatedAt] = 0
                        }
                    }
                    id
                }
                val root = "/api/shelf/$bookId/audio"
                suspend fun info(index: Int) = client.get("$root/$index/info?ticket=1") { bearerAuth(checkNotNull(token)) }.let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    assertTrue(it.headers[HttpHeaders.CacheControl].orEmpty().contains("no-store"))
                    JsonParser.parseString(it.bodyAsText()).asJsonObject
                }
                suspend fun playlist(url: String) = client.get(url).let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    it.bodyAsText()
                }
                suspend fun assertRange(url: String) {
                    val response = client.get(url) { header(HttpHeaders.Range, "bytes=2-4") }
                    assertEquals(HttpStatusCode.PartialContent, response.status)
                    assertEquals("bytes 2-4/10", response.headers[HttpHeaders.ContentRange])
                    assertEquals("234", response.bodyAsText())
                }

                val hls = info(0)
                assertTrue(hls["hls"].asBoolean)
                val masterUrl = assertNotNull(hls["src"], "The opted-in info response must provide a playable ticket URL").asString
                assertTrue(hls["expiresIn"].asLong in 1..7200)
                val childUrl = playlist(masterUrl).lineSequence().first { it.startsWith('/') }
                val child = playlist(childUrl)
                val keyUrl = child.substringAfter("URI=\"").substringBefore('"')
                val segmentUrl = child.lineSequence().first { it.startsWith('/') }
                val mp4 = info(1)
                assertFalse(mp4["hls"].asBoolean)
                val alias = info(2)
                assertFalse(alias["hls"].asBoolean)
                val aliasUrl = alias["src"].asString
                val redirected = client.get(aliasUrl)
                assertEquals(HttpStatusCode.OK, redirected.status)
                assertEquals("video/mp4", redirected.headers[HttpHeaders.ContentType])
                assertEquals("0123456789", redirected.bodyAsText())
                assertRange(aliasUrl)
                val getOnly = info(3)
                assertTrue(getOnly["hls"].asBoolean)
                assertTrue(playlist(getOnly["src"].asString).startsWith("#EXTM3U"))
                val suffixless = info(4)
                val rewritten = playlist(suffixless["src"].asString)
                assertTrue(rewritten.lineSequence().any { it.startsWith('/') })
                assertTrue(suffixless["hls"].asBoolean, "A suffixless playlist with an HLS MIME type needs HLS playback")
                for (url in listOf(masterUrl, childUrl, keyUrl, segmentUrl, mp4["src"].asString)) {
                    assertEquals(null, "http://localhost$url".toHttpUrl().queryParameter("token"))
                }
                assertEquals("0123456789", playlist(keyUrl))
                assertRange(segmentUrl)
                assertRange(mp4["src"].asString)
                assertEquals(HttpStatusCode.NotFound, client.get("$root/0?token=$token").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$root/1") { bearerAuth(checkNotNull(token)) }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get(masterUrl.replace("/audio/0/", "/audio/1/")).status)
                assertEquals(HttpStatusCode.Forbidden, client.get(masterUrl.replace("/shelf/$bookId/", "/shelf/${bookId + 1}/")).status)
                assertEquals(HttpStatusCode.Forbidden, client.get("$masterUrl&refresh=1").status)
                assertEquals(HttpStatusCode.Forbidden, client.get("$masterUrl&u=$base/track.mp4").status)
                val changed = "http://localhost$segmentUrl".toHttpUrl().newBuilder().setQueryParameter("u", "$base/other.mp4").build()
                assertEquals(HttpStatusCode.Forbidden, client.get("${changed.encodedPath}?${changed.encodedQuery}").status)
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/auth/me?${masterUrl.substringAfter('?')}").status)
                json("/api/auth/password", mapOf("oldPassword" to "test-password", "newPassword" to "new-test-password"))
                assertEquals(HttpStatusCode.Forbidden, client.get(segmentUrl).status)
            }
        } finally {
            upstream.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
