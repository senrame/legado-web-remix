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
import io.legado.web.service.isKnownDirectMediaPath
import io.legado.web.service.startsWithExtM3u
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DynamicHlsAndMediaRecoveryTest {

    @Test
    fun pathExtensionAndExtM3uSnifferHelpers() {
        assertTrue(isKnownDirectMediaPath("/audio/track.mp3"))
        assertTrue(isKnownDirectMediaPath("/video/clip.MP4"))
        assertFalse(isKnownDirectMediaPath("/api/play.php"))
        assertFalse(isKnownDirectMediaPath("/stream.asp"))
        assertFalse(isKnownDirectMediaPath("/v1.2/stream"))
        assertFalse(isKnownDirectMediaPath("/master.m3u8"))

        assertTrue(startsWithExtM3u("#EXTM3U\n#EXTINF:1,\nseg.ts".toByteArray()))
        assertTrue(startsWithExtM3u("\uFEFF  #EXTM3U\r\n".toByteArray()))
        assertFalse(startsWithExtM3u("#EXTM3U_FAKE\n".toByteArray()))
        assertFalse(startsWithExtM3u("00000018ftypmp42".toByteArray()))
    }

    @Test
    fun detectsDynamicPhpAspHeadUnsupportedHeadVsGetMismatchAndRedirects() {
        val dir = Files.createTempDirectory("dynamic-hls-").toFile()
        val expiredFetches = AtomicInteger()
        val htmlExpiredFetches = AtomicInteger()
        val poisonedRefetches = AtomicInteger()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val head = it.requestMethod == "HEAD"

                // HEAD unsupported -> 405 on dynamic ASP, binary PHP, and GET-only .m3u8->mp4 alias
                if (head && path in setOf("/stream.asp", "/binary.php", "/get-only-mp4.m3u8")) {
                    it.sendResponseHeaders(405, -1)
                    return@use
                }

                // Redirects
                val redirect = when (path) {
                    "/redirect-hls.php" -> "/cdn/index.m3u8"
                    "/get-only-mp4.m3u8" -> "/real.mp4"
                    "/alias-mp3.m3u8" -> "/audio.mp3"
                    else -> null
                }
                if (redirect != null) {
                    it.responseHeaders.set("Location", redirect)
                    it.sendResponseHeaders(302, -1)
                    return@use
                }

                // HEAD vs GET mismatch: HEAD returns ambiguous octet-stream, GET returns #EXTM3U
                if (head && path == "/ambiguous.php") {
                    it.responseHeaders.set("Content-Type", "application/octet-stream")
                    it.sendResponseHeaders(200, -1)
                    return@use
                }

                if (path == "/always-expired.mp4") {
                    expiredFetches.incrementAndGet()
                    val msg = "expired".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/plain")
                    it.sendResponseHeaders(403, if (head) -1 else msg.size.toLong())
                    if (!head) it.responseBody.write(msg)
                    return@use
                }

                if (path == "/chapter-expired") {
                    val body = "$base/always-expired.mp4".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/plain")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }

                // Expired .m3u8 returning 200 OK text/html error page -> chapter refresh supplies fresh playlist
                if (path == "/stale-html.m3u8") {
                    if (!head) htmlExpiredFetches.incrementAndGet()
                    val body = "<html><body>token expired</body></html>".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }
                if (path == "/chapter-stale-html") {
                    val body = "$base/play.php?id=refreshed".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/plain")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }
                if (path == "/chapter-poisoned-recovered") {
                    poisonedRefetches.incrementAndGet()
                    val body = "$base/media/m3u8?id=recovered".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }
                if (path == "/media/m3u8") {
                    val body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:5.0,\n$base/seg.ts\n#EXT-X-ENDLIST\n".toByteArray()
                    it.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }

                // Permanently broken .m3u8 returning 200 OK HTML even after refresh
                if (path == "/broken-html.m3u8") {
                    val body = "<html><body>not a playlist</body></html>".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }
                if (path == "/chapter-broken-html") {
                    val body = "$base/broken-html.m3u8".toByteArray()
                    it.responseHeaders.set("Content-Type", "text/plain")
                    it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                    if (!head) it.responseBody.write(body)
                    return@use
                }

                val playlist = when (path) {
                    "/play.php", "/stream.asp", "/ambiguous.php", "/cdn/index.m3u8" ->
                        "#EXTM3U\n#EXTINF:2,\nseg.ts\n#EXT-X-ENDLIST\n"
                    "/bom.m3u8" ->
                        "\uFEFF#EXTM3U\n#EXTINF:2,\nseg.ts\n#EXT-X-ENDLIST\n"
                    else -> null
                }
                if (playlist != null) {
                    val contentType = when (path) {
                        "/play.php" -> "application/vnd.apple.mpegurl"
                        "/stream.asp" -> "text/plain; charset=utf-8"
                        else -> "application/octet-stream"
                    }
                    val bytes = playlist.toByteArray()
                    it.responseHeaders.set("Content-Type", contentType)
                    it.sendResponseHeaders(200, if (head) -1 else bytes.size.toLong())
                    if (!head) it.responseBody.write(bytes)
                    return@use
                }

                val fullPayload = when (path) {
                    "/binary.php" -> "00000018ftypmp42"
                    "/audio.mp3" -> "ID3MP3PAYLOAD"
                    "/seg.ts" -> "TS-CHUNK"
                    else -> "MP4-PAYLOAD"
                }
                val contentType = when (path) {
                    "/binary.php" -> "application/octet-stream"
                    "/audio.mp3" -> "audio/mpeg"
                    "/seg.ts" -> "video/mp2t"
                    else -> "video/mp4"
                }
                val range = it.requestHeaders.getFirst("Range")
                if (!head && range == "bytes=2-5") {
                    val slice = fullPayload.substring(2, 6).toByteArray()
                    it.responseHeaders.set("Content-Type", contentType)
                    it.responseHeaders.set("Content-Range", "bytes 2-5/${fullPayload.length}")
                    it.sendResponseHeaders(206, slice.size.toLong())
                    it.responseBody.write(slice)
                    return@use
                }
                val bytes = fullPayload.toByteArray()
                it.responseHeaders.set("Content-Type", contentType)
                it.sendResponseHeaders(200, if (head) -1 else bytes.size.toLong())
                if (!head) it.responseBody.write(bytes)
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
                val registered = json("/api/auth/register", mapOf("username" to "hls-admin", "password" to "test-password"))
                token = registered["token"].asString
                val userId = registered["user"].asJsonObject["id"].asLong
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), HttpMethod.Put)
                val source = mapOf(
                    "bookSourceUrl" to base,
                    "bookSourceName" to "DynamicMedia",
                    "ruleContent" to mapOf("content" to "@js:result"),
                )
                json("/api/sources/import", mapOf("text" to GSON.toJson(listOf(source))))

                val chapters = listOf(
                    "$base/play.php?id=1" to "$base/ch/0",
                    "$base/stream.asp?vid=2" to "$base/ch/1",
                    "$base/ambiguous.php?id=3" to "$base/ch/2",
                    "$base/binary.php?id=4" to "$base/ch/3",
                    "$base/get-only-mp4.m3u8" to "$base/ch/4",
                    "$base/redirect-hls.php" to "$base/ch/5",
                    "$base/alias-mp3.m3u8" to "$base/ch/6",
                    "$base/always-expired.mp4" to "$base/chapter-expired",
                    "   " to "$base/ch/8",
                    "not-a-valid-media-url" to "$base/ch/9",
                    "$base/bom.m3u8" to "$base/ch/10",
                    "$base/stale-html.m3u8" to "$base/chapter-stale-html",
                    "$base/broken-html.m3u8" to "$base/chapter-broken-html",
                )
                val bookId = dbQuery {
                    val id = Books.insertAndGetId {
                        it[Books.userId] = userId
                        it[bookUrl] = "$base/book"
                        it[origin] = base
                        it[name] = "DynamicMedia"
                        it[createdAt] = 0
                    }.value
                    chapters.forEachIndexed { index, (content, chapterUrl) ->
                        Chapters.insert {
                            it[bookId] = id
                            it[Chapters.index] = index
                            it[Chapters.url] = chapterUrl
                            it[title] = "Ep $index"
                        }
                        ChapterContents.insert {
                            it[bookId] = id
                            it[ChapterContents.index] = index
                            it[ChapterContents.chapterUrl] = chapterUrl
                            it[ChapterContents.content] = content
                            it[updatedAt] = 0
                        }
                    }
                    id
                }

                suspend fun info(index: Int) = client.get("/api/shelf/$bookId/audio/$index/info?ticket=1") {
                    bearerAuth(checkNotNull(token))
                }

                // 0: .php returning explicit HLS Content-Type
                val phpHls = JsonParser.parseString(info(0).bodyAsText()).asJsonObject
                assertTrue(phpHls["hls"].asBoolean)
                val phpPlaylist = client.get(phpHls["src"].asString)
                assertEquals(HttpStatusCode.OK, phpPlaylist.status)
                assertTrue(phpPlaylist.headers[HttpHeaders.ContentType].orEmpty().contains("mpegurl"))
                val phpSegUrl = phpPlaylist.bodyAsText().lineSequence().first { it.startsWith("/") }
                assertEquals("TS-CHUNK", client.get(phpSegUrl).bodyAsText())

                // 1: .asp where HEAD returns 405 and GET returns text/plain #EXTM3U
                val aspHls = JsonParser.parseString(info(1).bodyAsText()).asJsonObject
                assertTrue(aspHls["hls"].asBoolean, ".asp with HEAD 405 + text/plain #EXTM3U must be detected as HLS")
                val aspPlaylist = client.get(aspHls["src"].asString)
                assertEquals(HttpStatusCode.OK, aspPlaylist.status)
                assertTrue(aspPlaylist.headers[HttpHeaders.ContentType].orEmpty().contains("mpegurl"))
                val aspSegUrl = aspPlaylist.bodyAsText().lineSequence().first { it.startsWith("/") }
                assertEquals("TS-CHUNK", client.get(aspSegUrl).bodyAsText())

                // 2: .php where HEAD returns application/octet-stream and GET returns #EXTM3U
                val ambigHls = JsonParser.parseString(info(2).bodyAsText()).asJsonObject
                assertTrue(ambigHls["hls"].asBoolean, ".php with HEAD octet-stream + GET #EXTM3U must be detected as HLS")
                assertTrue(client.get(ambigHls["src"].asString).bodyAsText().lineSequence().any { it.startsWith("/") })

                // 3: .php where HEAD returns 405 and GET returns binary MP4 as application/octet-stream (full payload + Range intact)
                val binMp4 = JsonParser.parseString(info(3).bodyAsText()).asJsonObject
                assertFalse(binMp4["hls"].asBoolean)
                val binFull = client.get(binMp4["src"].asString)
                assertEquals(HttpStatusCode.OK, binFull.status)
                assertEquals("00000018ftypmp42", binFull.bodyAsText())
                val binRange = client.get(binMp4["src"].asString) { header(HttpHeaders.Range, "bytes=2-5") }
                assertEquals(HttpStatusCode.PartialContent, binRange.status)
                assertEquals("0000", binRange.bodyAsText())

                // 4: .m3u8 where HEAD returns 405 and GET redirects to MP4
                val getOnlyMp4 = JsonParser.parseString(info(4).bodyAsText()).asJsonObject
                assertFalse(getOnlyMp4["hls"].asBoolean, "GET-only .m3u8 redirecting to MP4 must not be marked HLS")
                assertEquals("MP4-PAYLOAD", client.get(getOnlyMp4["src"].asString).bodyAsText())

                // 5: .php redirecting to .m3u8 with application/octet-stream
                val redirHls = JsonParser.parseString(info(5).bodyAsText()).asJsonObject
                assertTrue(redirHls["hls"].asBoolean, ".php redirecting to .m3u8 must be detected as HLS")

                // 6: .m3u8 redirecting to .mp3 (audio/mpeg)
                val aliasMp3 = JsonParser.parseString(info(6).bodyAsText()).asJsonObject
                assertFalse(aliasMp3["hls"].asBoolean, ".m3u8 redirecting to audio/mpeg must not be marked HLS")

                // 7: Expired upstream after automatic single backend refresh sets X-Media-Refreshed: 1
                val expiredInfo = JsonParser.parseString(info(7).bodyAsText()).asJsonObject
                val expiredResp = client.get(expiredInfo["src"].asString)
                assertEquals(HttpStatusCode.Forbidden, expiredResp.status)
                assertEquals("1", expiredResp.headers["X-Media-Refreshed"])
                assertEquals(2, expiredFetches.get(), "Backend openMedia should try cached once and refreshed once")

                // 8: Empty content produces clear empty-content error
                val emptyResp = info(8)
                assertEquals(HttpStatusCode.BadRequest, emptyResp.status)
                assertTrue(emptyResp.bodyAsText().contains("正文为空"))

                // 9: Invalid format produces clear invalid-format error
                val invalidResp = info(9)
                assertEquals(HttpStatusCode.BadRequest, invalidResp.status)
                assertTrue(invalidResp.bodyAsText().contains("播放地址格式无效"))

                // 10: UTF-8 BOM HLS playlist keeps #EXTM3U header intact and rewrites segment URL
                val bomInfo = JsonParser.parseString(info(10).bodyAsText()).asJsonObject
                assertTrue(bomInfo["hls"].asBoolean)
                val bomBody = client.get(bomInfo["src"].asString).bodyAsText()
                assertEquals("#EXTM3U", bomBody.lineSequence().first().trim(), "UTF-8 BOM must not corrupt #EXTM3U header")
                val bomSegUrl = bomBody.lineSequence().first { it.startsWith("/") }
                assertEquals("TS-CHUNK", client.get(bomSegUrl).bodyAsText())

                // 11: Expired .m3u8 returning 200 OK text/html triggers automatic single refresh and recovers
                val staleHtmlInfo = JsonParser.parseString(info(11).bodyAsText()).asJsonObject
                assertTrue(staleHtmlInfo["hls"].asBoolean)
                val recoveredPl = client.get(staleHtmlInfo["src"].asString)
                assertEquals(HttpStatusCode.OK, recoveredPl.status)
                assertEquals(1, htmlExpiredFetches.get(), "Stale HTML .m3u8 should be fetched once before auto-refresh")
                assertEquals("#EXTM3U", recoveredPl.bodyAsText().lineSequence().first().trim())

                // 12: Permanently broken .m3u8 returning 200 OK text/html fails cleanly with 400 invalid playlist
                val brokenHtmlInfo = JsonParser.parseString(info(12).bodyAsText()).asJsonObject
                val brokenResp = client.get(brokenHtmlInfo["src"].asString)
                assertEquals(HttpStatusCode.BadRequest, brokenResp.status)
                assertTrue(brokenResp.bodyAsText().contains("播放列表格式无效"))

                // 13: Poisoned cached error text on an explicit video book auto-refreshes once and recovers to /media/m3u8 HLS
                val videoBookId = dbQuery {
                    val vid = Books.insertAndGetId {
                        it[Books.userId] = userId
                        it[bookUrl] = "$base/video-book"
                        it[origin] = base
                        it[name] = "PoisonedCacheVideo"
                        it[type] = io.legado.app.constant.BookType.video
                        it[createdAt] = 0
                    }.value
                    Chapters.insert {
                        it[Chapters.bookId] = vid
                        it[Chapters.index] = 0
                        it[Chapters.url] = "$base/chapter-poisoned-recovered"
                        it[title] = "Ep 1"
                    }
                    ChapterContents.insert {
                        it[ChapterContents.bookId] = vid
                        it[ChapterContents.index] = 0
                        it[ChapterContents.chapterUrl] = "$base/chapter-poisoned-recovered"
                        it[ChapterContents.content] = "解析失败，请刷新目录后重试"
                        it[updatedAt] = 0
                    }
                    vid
                }
                val recoveredInfoResp = client.get("/api/shelf/$videoBookId/audio/0/info?ticket=1") {
                    bearerAuth(checkNotNull(token))
                }
                assertEquals(HttpStatusCode.OK, recoveredInfoResp.status, recoveredInfoResp.bodyAsText())
                val recoveredInfo = JsonParser.parseString(recoveredInfoResp.bodyAsText()).asJsonObject
                assertTrue(recoveredInfo["hls"].asBoolean, "Extensionless /media/m3u8 must be detected as HLS")
                assertEquals(1, poisonedRefetches.get(), "Poisoned cache must auto-refresh once on first info call")
                val recoveredM3u8 = client.get(recoveredInfo["src"].asString)
                assertEquals(HttpStatusCode.OK, recoveredM3u8.status)
                assertEquals("#EXTM3U", recoveredM3u8.bodyAsText().lineSequence().first().trim())

                // 14: Unplayable error text is not cacheable for explicit audio/video books
                assertFalse(
                    io.legado.web.service.isCacheableChapterContent(
                        io.legado.app.constant.BookType.video,
                        "解析失败，请刷新目录后重试",
                    ),
                )
                assertTrue(
                    io.legado.web.service.isCacheableChapterContent(
                        io.legado.app.constant.BookType.video,
                        "$base/media/m3u8?id=1",
                    ),
                )
            }
        } finally {
            upstream.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
