package io.legado.web

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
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
import io.ktor.server.testing.testApplication
import io.legado.app.constant.BookType
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.db.Books
import io.legado.web.db.ChapterContents
import io.legado.web.db.Chapters
import io.legado.web.db.dbQuery
import io.legado.web.service.findDisguisedTsOffset
import io.legado.web.service.rewriteDashManifest
import io.legado.web.service.startsWithDashMpd
import io.legado.web.service.startsWithFlvHeader
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaFormatAndCallbackTest {

    private fun buildTsPackets(count: Int): ByteArray {
        val out = ByteArray(count * 188)
        for (i in 0 until count) {
            out[i * 188] = 0x47.toByte()
            out[i * 188 + 1] = (0x40 + (i and 0x0f)).toByte()
        }
        return out
    }

    @Test
    fun disguisedTsDetectionAndDashFlvUnitHelpers() {
        val ts = buildTsPackets(4)
        // PNG header + TS
        val pngHeader = ByteArray(64).apply {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this)
        }
        assertEquals(64, findDisguisedTsOffset(pngHeader + ts, 64 + ts.size, "image/png"))

        // JPEG header + TS
        val jpgHeader = ByteArray(40).apply {
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()).copyInto(this)
        }
        assertEquals(40, findDisguisedTsOffset(jpgHeader + ts, 40 + ts.size, "application/octet-stream"))

        // GIF header (first byte is 0x47 'G'!) + TS
        val gifHeader = ByteArray(35).apply {
            "GIF89a".toByteArray(Charsets.US_ASCII).copyInto(this)
        }
        assertEquals(35, findDisguisedTsOffset(gifHeader + ts, 35 + ts.size, "image/gif"))

        // Native TS must NOT be stripped
        assertEquals(0, findDisguisedTsOffset(ts, ts.size, "video/mp2t"))

        // Non-image binary (e.g. MP4 / AES ciphertext) must NOT be stripped
        val randomBinary = ByteArray(64) { 0x12 } + ts
        assertEquals(0, findDisguisedTsOffset(randomBinary, randomBinary.size, "application/octet-stream"))

        // DASH & FLV magic helpers
        assertTrue(startsWithDashMpd("\uFEFF<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"/>".toByteArray()))
        assertFalse(startsWithDashMpd("<html><body>not dash</body></html>".toByteArray()))
        assertTrue(startsWithFlvHeader(byteArrayOf(0x46, 0x4C, 0x56, 0x01, 0x05)))
        assertFalse(startsWithFlvHeader("MP4DATA".toByteArray()))

        // XXE must be rejected
        assertFailsWith<BadRequestException> {
            rewriteDashManifest(
                xmlText = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><MPD>&xxe;</MPD>""",
                manifestUrl = "https://cdn.example.test/v/stream.mpd".toHttpUrl(),
                headers = emptyMap(),
                explicitOptionKeys = emptySet(),
                loginHeaderKeys = emptySet(),
                prefixProxyUrl = { _, _ -> "/dash/p/" },
                exactChildProxyUrl = { "/media?u=$it" },
            )
        }

        // Root-relative template with $RepresentationID$ subdirectory and xlink:href stripping
        val rewritten = rewriteDashManifest(
            xmlText = """
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:xlink="http://www.w3.org/1999/xlink">
                  <Period xlink:href="https://evil.example.org/p.xml">
                    <AdaptationSet mimeType="video/mp4">
                      <SegmentTemplate initialization="/cdn/dash/init.mp4" media="/cdn/dash/${'$'}RepresentationID${'$'}/seg-${'$'}Number${'$'}.m4s"/>
                    </AdaptationSet>
                  </Period>
                </MPD>
            """.trimIndent(),
            manifestUrl = "https://cdn.example.test/v/stream.mpd".toHttpUrl(),
            headers = emptyMap(),
            explicitOptionKeys = emptySet(),
            loginHeaderKeys = emptySet(),
            prefixProxyUrl = { dir, _ -> "/dash/${dir.encodedPath.trim('/').replace('/', '_')}/" },
            exactChildProxyUrl = { "/exact?u=$it" },
        )
        assertFalse(rewritten.contains("xlink:href"), rewritten)
        assertTrue(rewritten.contains("/dash/cdn_dash/\$RepresentationID\$/seg-\$Number\$.m4s"), rewritten)
        assertTrue(rewritten.contains("initialization=\"/exact?u=https://cdn.example.test/cdn/dash/init.mp4\""), rewritten)
    }

    @Test
    fun disguisedTsDashFlvTsSubContentAndSourceCallbacksEndToEnd() {
        val dir = Files.createTempDirectory("media-format-cb-").toFile()
        val tsPayload = buildTsPackets(4)
        val pngHeader = ByteArray(64).apply {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this)
        }
        val disguisedChunk = pngHeader + tsPayload
        val flvBytes = byteArrayOf(0x46, 0x4C, 0x56, 0x01, 0x05, 0x00, 0x00, 0x00, 0x09) + ByteArray(64) { 0x22 }

        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { ex ->
            ex.use {
                val path = it.requestURI.path
                val head = it.requestMethod == "HEAD"
                when (path) {
                    "/hls/disguised.m3u8" -> {
                        val m3u8 = "#EXTM3U\n#EXTINF:2,\nchunk.png\n#EXT-X-ENDLIST\n".toByteArray()
                        it.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl")
                        it.sendResponseHeaders(200, if (head) -1 else m3u8.size.toLong())
                        if (!head) it.responseBody.write(m3u8)
                    }
                    "/hls/chunk.png" -> {
                        val range = it.requestHeaders.getFirst("Range")
                        it.responseHeaders.set("Content-Type", "image/png")
                        if (!head && range == "bytes=0-63") {
                            it.responseHeaders.set("Content-Range", "bytes 0-63/${disguisedChunk.size}")
                            it.sendResponseHeaders(206, 64L)
                            it.responseBody.write(disguisedChunk.copyOfRange(0, 64))
                        } else {
                            it.sendResponseHeaders(200, if (head) -1 else disguisedChunk.size.toLong())
                            if (!head) it.responseBody.write(disguisedChunk)
                        }
                    }
                    "/dash/stream.mpd" -> {
                        val mpd = """<?xml version="1.0" encoding="UTF-8"?>
                            |<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
                            |  <Period>
                            |    <AdaptationSet mimeType="video/mp4">
                            |      <SegmentTemplate initialization="init.mp4" media="chunk-${'$'}Number${'$'}.m4s" startNumber="1"/>
                            |      <Representation id="1" bandwidth="500000"/>
                            |    </AdaptationSet>
                            |  </Period>
                            |</MPD>
                        """.trimMargin().toByteArray()
                        it.responseHeaders.set("Content-Type", "application/dash+xml")
                        it.sendResponseHeaders(200, if (head) -1 else mpd.size.toLong())
                        if (!head) it.responseBody.write(mpd)
                    }
                    "/dash/chunk-1.m4s" -> {
                        val seg = "DASH-SEG-1".toByteArray()
                        it.responseHeaders.set("Content-Type", "video/iso.segment")
                        it.sendResponseHeaders(200, if (head) -1 else seg.size.toLong())
                        if (!head) it.responseBody.write(seg)
                    }
                    "/dash/xxe.mpd" -> {
                        val xxe = """<?xml version="1.0"?><!DOCTYPE m [<!ENTITY x SYSTEM "file:///etc/hosts">]><MPD>&x;</MPD>""".toByteArray()
                        it.responseHeaders.set("Content-Type", "application/dash+xml")
                        it.sendResponseHeaders(200, if (head) -1 else xxe.size.toLong())
                        if (!head) it.responseBody.write(xxe)
                    }
                    "/ch/4" -> {
                        val body = "$base/dash/xxe.mpd".toByteArray()
                        it.responseHeaders.set("Content-Type", "text/plain")
                        it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                        if (!head) it.responseBody.write(body)
                    }
                    "/live.php" -> {
                        if (head) {
                            it.sendResponseHeaders(405, -1)
                        } else {
                            it.responseHeaders.set("Content-Type", "application/octet-stream")
                            it.sendResponseHeaders(200, flvBytes.size.toLong())
                            it.responseBody.write(flvBytes)
                        }
                    }
                    "/clip.ts" -> {
                        it.responseHeaders.set("Content-Type", "video/mp2t")
                        it.sendResponseHeaders(200, if (head) -1 else tsPayload.size.toLong())
                        if (!head) it.responseBody.write(tsPayload)
                    }
                    else -> it.sendResponseHeaders(404, -1)
                }
            }
        }
        upstream.start()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                suspend fun json(path: String, body: Any?, token: String? = null, method: HttpMethod = HttpMethod.Post): JsonObject =
                    client.request(path) {
                        this.method = method
                        token?.let { bearerAuth(it) }
                        if (body != null) {
                            contentType(ContentType.Application.Json)
                            setBody(GSON.toJson(body))
                        }
                    }.let { res ->
                        assertEquals(HttpStatusCode.OK, res.status, "$method $path -> ${res.bodyAsText()}")
                        JsonParser.parseString(res.bodyAsText()).asJsonObject
                    }

                val adminReg = json("/api/auth/register", mapOf("username" to "owner", "password" to "pass1234"))
                var ownerToken = adminReg["token"].asString
                val ownerId = adminReg["user"].asJsonObject["id"].asLong
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), ownerToken, HttpMethod.Put)
                val otherReg = json("/api/admin/users", mapOf("username" to "other", "password" to "pass1234"), ownerToken)
                assertTrue(otherReg["id"].asLong > 0)
                val otherToken = json("/api/auth/login", mapOf("username" to "other", "password" to "pass1234"))["token"].asString

                val callbackJs = """
                    if (event == "clickCustomButton") {
                      java.toast("cb:" + book.name + ":" + (chapter ? chapter.title : ""));
                      java.showPhoto("https://img.example.test/cover.png");
                      java.showPhoto("javascript:alert(1)");
                      java.showPhoto("data:image/svg+xml;base64,PHN2Zz4=");
                      java.refreshContent();
                      "cb-ok";
                    }
                """.trimIndent()
                json(
                    "/api/sources/import",
                    mapOf(
                        "isPublic" to true,
                        "text" to GSON.toJson(
                            listOf(
                                mapOf(
                                    "bookSourceUrl" to base,
                                    "bookSourceName" to "MediaCallbackSource",
                                    "bookSourceType" to 4,
                                    "eventListener" to true,
                                    "customButton" to true,
                                    "ruleContent" to mapOf(
                                        "content" to "@js:result",
                                        "callBackJs" to callbackJs,
                                    ),
                                )
                            )
                        ),
                    ),
                    ownerToken,
                )

                val bookId = dbQuery {
                    val id = Books.insertAndGetId {
                        it[Books.userId] = ownerId
                        it[bookUrl] = "$base/book/media"
                        it[origin] = base
                        it[originName] = "MediaCallbackSource"
                        it[name] = "Media Book"
                        it[type] = BookType.video
                        it[createdAt] = 0
                    }.value
                    val chapters = listOf(
                        Triple("$base/hls/disguised.m3u8", "Ep Disguised", """{"lyric":"[00:01.00]Line1","danmaku":"<i><d p=\"1.5,1,25,16777215,0,0,0,0\">Hi</d></i>"}"""),
                        Triple("$base/dash/stream.mpd", "Ep Dash", null),
                        Triple("$base/live.php", "Ep Flv", null),
                        Triple("$base/clip.ts", "Ep Ts", null),
                        Triple("$base/dash/xxe.mpd", "Ep Xxe", null),
                    )
                    chapters.forEachIndexed { idx, (mediaUrl, title, variable) ->
                        val chUrl = "$base/ch/$idx"
                        Chapters.insert {
                            it[bookId] = id
                            it[index] = idx
                            it[url] = chUrl
                            it[Chapters.title] = title
                            it[Chapters.variable] = variable
                        }
                        ChapterContents.insert {
                            it[bookId] = id
                            it[index] = idx
                            it[chapterUrl] = chUrl
                            it[content] = mediaUrl
                            it[updatedAt] = 0
                        }
                    }
                    id
                }

                // 1) Book metadata surfaces hasEventListener & hasCustomButton
                val bookDto = json("/api/shelf/$bookId", null, ownerToken, HttpMethod.Get)
                assertTrue(bookDto["hasEventListener"].asBoolean)
                assertTrue(bookDto["hasCustomButton"].asBoolean)

                // 2) Disguised PNG-header HLS TS segment stripping + Range passthrough + subContent
                val ep0Info = json("/api/shelf/$bookId/audio/0/info?ticket=1", null, ownerToken, HttpMethod.Get)
                assertEquals("hls", ep0Info["streamType"].asString)
                assertTrue(ep0Info["hls"].asBoolean)
                assertTrue(ep0Info["hasLyric"].asBoolean)
                assertTrue(ep0Info["hasDanmaku"].asBoolean)

                val subOk = json("/api/shelf/$bookId/audio/0/sub", null, ownerToken, HttpMethod.Get)
                assertEquals("[00:01.00]Line1", subOk["lyric"].asString)
                assertTrue(subOk["danmaku"].asString.contains("Hi"))
                val subOther = client.get("/api/shelf/$bookId/audio/0/sub") { bearerAuth(otherToken) }
                assertEquals(HttpStatusCode.NotFound, subOther.status)

                val m3u8Text = client.get(ep0Info["src"].asString).let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    it.bodyAsText()
                }
                val chunkProxyUrl = m3u8Text.lineSequence().first { it.startsWith("/api/shelf/") }
                val strippedRes = client.get(chunkProxyUrl)
                assertEquals(HttpStatusCode.OK, strippedRes.status)
                assertEquals("video/mp2t", strippedRes.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals(tsPayload.size.toString(), strippedRes.headers[HttpHeaders.ContentLength])
                assertContentEquals(tsPayload, strippedRes.bodyAsBytes())

                // Range 206 must NOT strip leading bytes
                val rangeRes = client.get(chunkProxyUrl) { header(HttpHeaders.Range, "bytes=0-63") }
                assertEquals(HttpStatusCode.PartialContent, rangeRes.status)
                assertContentEquals(pngHeader, rangeRes.bodyAsBytes())

                // 3) DASH MPD proxy rewriting + security boundaries
                val ep1Info = json("/api/shelf/$bookId/audio/1/info?ticket=1", null, ownerToken, HttpMethod.Get)
                assertEquals("dash", ep1Info["streamType"].asString)
                assertFalse(ep1Info["hls"].asBoolean)

                val mpdRes = client.get(ep1Info["src"].asString)
                assertEquals(HttpStatusCode.OK, mpdRes.status)
                assertTrue(mpdRes.headers[HttpHeaders.ContentType].orEmpty().startsWith("application/dash+xml"))
                val mpdXml = mpdRes.bodyAsText()
                val basePrefix = Regex("<BaseURL>([^<]+)</BaseURL>").find(mpdXml)?.groupValues?.get(1)
                assertTrue(basePrefix != null && basePrefix.startsWith("/api/shelf/$bookId/audio/1/dash/"), mpdXml)

                // Valid DASH segment fetch succeeds
                val dashSegRes = client.get("${basePrefix}chunk-1.m4s")
                assertEquals(HttpStatusCode.OK, dashSegRes.status)
                assertEquals("DASH-SEG-1", dashSegRes.bodyAsText())

                // Path traversal, backslash/script injection & cross-chapter prefix reuse rejected
                val prefixToken = basePrefix.removePrefix("/api/shelf/$bookId/audio/1/dash/").trimEnd('/')
                val traversalStatus = client.get("/api/shelf/$bookId/audio/1/dash/$prefixToken/%2e%2e/secret").status
                assertTrue(traversalStatus == HttpStatusCode.Forbidden || traversalStatus == HttpStatusCode.NotFound, "status=$traversalStatus")
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/shelf/$bookId/audio/1/dash/$prefixToken/bad%5cpath").status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/shelf/$bookId/audio/1/dash/$prefixToken/chunk-1.m4s?x=,@js:1").status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/shelf/$bookId/audio/0/dash/$prefixToken/chunk-1.m4s").status)

                // 4) Dynamic FLV and bare TS detection
                val ep2Info = json("/api/shelf/$bookId/audio/2/info?ticket=1", null, ownerToken, HttpMethod.Get)
                assertEquals("flv", ep2Info["streamType"].asString)
                assertFalse(ep2Info["hls"].asBoolean)

                val ep3Info = json("/api/shelf/$bookId/audio/3/info?ticket=1", null, ownerToken, HttpMethod.Get)
                assertEquals("ts", ep3Info["streamType"].asString)
                assertFalse(ep3Info["hls"].asBoolean)

                // 5) XXE MPD returns 400
                val ep4Info = json("/api/shelf/$bookId/audio/4/info?ticket=1", null, ownerToken, HttpMethod.Get)
                val xxeRes = client.get(ep4Info["src"].asString)
                assertEquals(HttpStatusCode.BadRequest, xxeRes.status)

                // 6) Source callback execution + showPhoto filtering + allowlist + user isolation
                val cbRes = json("/api/shelf/$bookId/callback", mapOf("event" to "clickCustomButton", "index" to 0), ownerToken)
                assertTrue(cbRes["ok"].asBoolean)
                assertEquals("cb-ok", cbRes["result"].asString)
                assertEquals(listOf("cb:Media Book:Ep Disguised"), cbRes["messages"].asJsonArray.map { it.asString })
                assertEquals(listOf("https://img.example.test/cover.png"), cbRes["photos"].asJsonArray.map { it.asString })
                assertEquals(listOf("refreshContent"), cbRes["events"].asJsonArray.map { it.asString })

                val badEvent = client.post("/api/shelf/$bookId/callback") {
                    bearerAuth(ownerToken)
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(mapOf("event" to "arbitraryEvent")))
                }
                assertEquals(HttpStatusCode.BadRequest, badEvent.status)

                val otherCb = client.post("/api/shelf/$bookId/callback") {
                    bearerAuth(otherToken)
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(mapOf("event" to "clickCustomButton")))
                }
                assertEquals(HttpStatusCode.NotFound, otherCb.status)

                // 7) Password change revokes existing DASH prefix tokens
                val changed = json(
                    "/api/auth/password",
                    mapOf("oldPassword" to "pass1234", "newPassword" to "pass5678"),
                    ownerToken,
                )
                ownerToken = changed["token"].asString
                assertTrue(ownerToken.isNotBlank())
                assertEquals(HttpStatusCode.Forbidden, client.get("${basePrefix}chunk-1.m4s").status)
            }
        } finally {
            upstream.stop(0)
            dir.deleteRecursively()
        }
    }
}
