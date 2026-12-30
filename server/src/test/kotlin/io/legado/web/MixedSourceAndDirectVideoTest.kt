package io.legado.web

import com.google.gson.JsonObject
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
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.testApplication
import io.legado.app.constant.BookType
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.source.SourceVerificationHelp
import io.legado.app.utils.GSON
import io.legado.web.db.Books
import io.legado.web.db.ChapterContents
import io.legado.web.db.Chapters
import io.legado.web.db.dbQuery
import io.legado.web.security.NetworkGuard
import io.legado.web.webview.ChallengeSolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MixedSourceAndDirectVideoTest {

    @Test
    fun mixedTypeBookRoutesChaptersPerContentWithoutMutatingBookType() {
        val prevScope = ChallengeSolver.scope
        val prevVideoHandler = SourceHelp.videoPlayerHandler
        val prevVerifyHandler = SourceVerificationHelp.handler
        val dir = Files.createTempDirectory("mixed-book-").toFile()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val head = it.requestMethod == "HEAD"
                when (path) {
                    "/video.m3u8", "/dynamic.php" -> {
                        val body = "#EXTM3U\n#EXTINF:2,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray()
                        it.responseHeaders.set("Content-Type", if (path == "/dynamic.php") "text/plain" else "application/vnd.apple.mpegurl")
                        it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                        if (!head) it.responseBody.write(body)
                    }
                    "/seg.ts" -> {
                        val body = "MIXED-TS-DATA".toByteArray()
                        it.responseHeaders.set("Content-Type", "video/mp2t")
                        it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                        if (!head) it.responseBody.write(body)
                    }
                    "/episode.mp3" -> {
                        val full = "ID3-AUDIO-0123456789"
                        val range = it.requestHeaders.getFirst("Range")
                        it.responseHeaders.set("Content-Type", "audio/mpeg")
                        if (!head && range == "bytes=4-8") {
                            val slice = full.substring(4, 9).toByteArray()
                            it.responseHeaders.set("Content-Range", "bytes 4-8/${full.length}")
                            it.sendResponseHeaders(206, slice.size.toLong())
                            it.responseBody.write(slice)
                        } else {
                            val body = full.toByteArray()
                            it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                            if (!head) it.responseBody.write(body)
                        }
                    }
                    else -> it.sendResponseHeaders(404, -1)
                }
            }
        }
        upstream.start()
        try {
            val inlineM3u8 = "data:application/vnd.apple.mpegurl;base64," +
                Base64.getEncoder().encodeToString("#EXTM3U\n#EXTINF:1,\n$base/seg.ts\n#EXT-X-ENDLIST\n".toByteArray())
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                var token: String? = null
                suspend fun json(path: String, body: Any, method: HttpMethod = HttpMethod.Post): JsonObject = client.request(path) {
                    this.method = method
                    token?.let { bearerAuth(it) }
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(body))
                }.let { response ->
                    assertEquals(HttpStatusCode.OK, response.status, path)
                    JsonParser.parseString(response.bodyAsText()).asJsonObject
                }
                val registered = json("/api/auth/register", mapOf("username" to "mixed-admin", "password" to "test-password"))
                token = registered["token"].asString
                val userId = registered["user"].asJsonObject["id"].asLong
                json("/api/admin/settings", mapOf("privateNetworkAllowlist" to "127.0.0.1"), HttpMethod.Put)
                json("/api/sources/import", mapOf("text" to GSON.toJson(listOf(mapOf(
                    "bookSourceUrl" to base,
                    "bookSourceName" to "MixedSource",
                    "bookSourceType" to 0,
                )))))

                val chapterContents = listOf(
                    "第一章 序幕\n少年沿着青石台阶走入山门，微风拂面，远山云雾缭绕，故事由此展开。",
                    """<img src="$base/img/p1.jpg"><img src="$base/img/p2.jpg">""",
                    "$base/episode.mp3",
                    "$base/video.m3u8",
                    inlineM3u8,
                    """这是一段超过四十个字的小说正文，中间夹杂了一张插图，但本质上依然是普通文字章节，不应被误判为漫画。<img src="$base/img/illust.jpg">后续还有更多文字描写场景。""",
                    """$base/dynamic.php?id=7,{"headers":{"User-Agent":"Mozilla/5.0 (Linux; Android 14)"}}""",
                )
                val bookId = dbQuery {
                    val id = Books.insertAndGetId {
                        it[Books.userId] = userId
                        it[bookUrl] = "$base/book/mixed"
                        it[origin] = base
                        it[originName] = "MixedSource"
                        it[name] = "Mixed Book"
                        it[type] = BookType.text
                        it[createdAt] = 0
                    }.value
                    chapterContents.forEachIndexed { index, raw ->
                        val url = "$base/ch/$index"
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
                            it[content] = raw
                            it[updatedAt] = 0
                        }
                    }
                    id
                }

                suspend fun content(index: Int): JsonObject = client.get("/api/shelf/$bookId/content/$index") {
                    bearerAuth(checkNotNull(token))
                }.let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    JsonParser.parseString(it.bodyAsText()).asJsonObject
                }

                suspend fun audioInfo(index: Int): JsonObject = client.get("/api/shelf/$bookId/audio/$index/info?ticket=1") {
                    bearerAuth(checkNotNull(token))
                }.let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    JsonParser.parseString(it.bodyAsText()).asJsonObject
                }

                // Per-chapter flags from /content
                val c0 = content(0)
                assertFalse(c0["video"].asBoolean)
                assertFalse(c0["audio"].asBoolean)
                assertFalse(c0["image"].asBoolean)

                val c1 = content(1)
                assertFalse(c1["video"].asBoolean)
                assertFalse(c1["audio"].asBoolean)
                assertTrue(c1["image"].asBoolean, "Comic chapter must report image=true")

                val c2 = content(2)
                assertFalse(c2["video"].asBoolean)
                assertTrue(c2["audio"].asBoolean, "Audio chapter must report audio=true")
                assertFalse(c2["image"].asBoolean)

                val c3 = content(3)
                assertTrue(c3["video"].asBoolean, "HLS chapter must report video=true")
                assertFalse(c3["audio"].asBoolean)
                assertFalse(c3["image"].asBoolean)

                val c4 = content(4)
                assertTrue(c4["video"].asBoolean, "Inline M3U8 chapter must report video=true")
                assertFalse(c4["audio"].asBoolean)
                assertFalse(c4["image"].asBoolean)

                val c5 = content(5)
                assertFalse(c5["video"].asBoolean)
                assertFalse(c5["audio"].asBoolean)
                assertFalse(c5["image"].asBoolean, "Illustrated prose chapter must stay text (image=false)")

                // Loading video/audio/comic chapters must NEVER permanently mutate Books.type!
                val dbType = dbQuery { Books.selectAll().where { Books.id eq bookId }.single()[Books.type] }
                assertEquals(BookType.text, dbType, "Mixed-type book must keep original Books.type")
                val bookDto = client.get("/api/shelf/$bookId") { bearerAuth(checkNotNull(token)) }.let {
                    assertEquals(HttpStatusCode.OK, it.status)
                    JsonParser.parseString(it.bodyAsText()).asJsonObject
                }
                assertFalse(bookDto["isVideo"].asBoolean)
                assertFalse(bookDto["isAudio"].asBoolean)
                assertFalse(bookDto["isImage"].asBoolean)

                // Audio/Video player info endpoint reports chapterType so players can switch seamlessly
                val info0 = audioInfo(0)
                assertEquals("text", info0["chapterType"].asString)
                assertNull(info0["src"])

                val info1 = audioInfo(1)
                assertEquals("image", info1["chapterType"].asString)
                assertNull(info1["src"])

                val info2 = audioInfo(2)
                assertEquals("audio", info2["chapterType"].asString)
                assertFalse(info2["hls"].asBoolean)
                val mp3Range = client.get(info2["src"].asString) { header(HttpHeaders.Range, "bytes=4-8") }
                assertEquals(HttpStatusCode.PartialContent, mp3Range.status)
                assertEquals("AUDIO", mp3Range.bodyAsText())

                val info3 = audioInfo(3)
                assertEquals("video", info3["chapterType"].asString)
                assertTrue(info3["hls"].asBoolean)
                val hlsPlaylist = client.get(info3["src"].asString).bodyAsText()
                val segUrl = hlsPlaylist.lineSequence().first { it.startsWith("/") }
                assertEquals("MIXED-TS-DATA", client.get(segUrl).bodyAsText())

                val info4 = audioInfo(4)
                assertEquals("video", info4["chapterType"].asString)
                assertTrue(info4["hls"].asBoolean)
                val inlinePlaylist = client.get(info4["src"].asString).bodyAsText()
                val inlineSegUrl = inlinePlaylist.lineSequence().first { it.startsWith("/") }
                assertEquals("MIXED-TS-DATA", client.get(inlineSegUrl).bodyAsText())

                // Chapter 6: Dynamic .php URL with spaces inside ,{"headers":{"User-Agent":"Mozilla/5.0 ..."}}
                // must NOT be misclassified as text in AudioService.info
                val info6 = audioInfo(6)
                assertNull(info6["chapterType"])
                assertTrue(info6["hls"].asBoolean, "Dynamic .php URL with spaced UA header option must probe as HLS")
                val dynPlaylist = client.get(info6["src"].asString).bodyAsText()
                val dynSegUrl = dynPlaylist.lineSequence().first { it.startsWith("/") }
                assertEquals("MIXED-TS-DATA", client.get(dynSegUrl).bodyAsText())
            }
        } finally {
            ChallengeSolver.scope = prevScope
            SourceHelp.videoPlayerHandler = prevVideoHandler
            SourceVerificationHelp.handler = prevVerifyHandler
            upstream.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun openVideoPlayerUsesInAppDirectPlayerWithUserIsolationAndFallback() = runBlocking {
        val prevScope = ChallengeSolver.scope
        val prevVideoHandler = SourceHelp.videoPlayerHandler
        val prevVerifyHandler = SourceVerificationHelp.handler
        val dir = Files.createTempDirectory("direct-video-").toFile()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val upstreamBase = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val head = it.requestMethod == "HEAD"
                when (path) {
                    "/direct.php" -> {
                        if (it.requestHeaders.getFirst("X-Direct-Play") != "ok") {
                            it.sendResponseHeaders(403, -1)
                            return@use
                        }
                        if (head) {
                            it.sendResponseHeaders(405, -1)
                            return@use
                        }
                        val body = "#EXTM3U\n#EXTINF:2,\nchunk.ts\n#EXT-X-ENDLIST\n".toByteArray()
                        it.responseHeaders.set("Content-Type", "text/plain")
                        it.sendResponseHeaders(200, body.size.toLong())
                        it.responseBody.write(body)
                    }
                    "/chunk.ts" -> {
                        if (it.requestHeaders.getFirst("X-Direct-Play") != "ok") {
                            it.sendResponseHeaders(403, -1)
                            return@use
                        }
                        val body = "DIRECT-HLS-SEG".toByteArray()
                        it.responseHeaders.set("Content-Type", "video/mp2t")
                        it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                        if (!head) it.responseBody.write(body)
                    }
                    "/clip.mp4" -> {
                        val full = "0123456789MP4"
                        val range = it.requestHeaders.getFirst("Range")
                        it.responseHeaders.set("Content-Type", "video/mp4")
                        if (!head && range == "bytes=2-5") {
                            val slice = full.substring(2, 6).toByteArray()
                            it.responseHeaders.set("Content-Range", "bytes 2-5/${full.length}")
                            it.sendResponseHeaders(206, slice.size.toLong())
                            it.responseBody.write(slice)
                        } else {
                            val body = full.toByteArray()
                            it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                            if (!head) it.responseBody.write(body)
                        }
                    }
                    "/inline-seg.ts" -> {
                        val body = "INLINE-DIRECT-SEG".toByteArray()
                        it.responseHeaders.set("Content-Type", "video/mp2t")
                        it.sendResponseHeaders(200, if (head) -1 else body.size.toLong())
                        if (!head) it.responseBody.write(body)
                    }
                    else -> it.sendResponseHeaders(404, -1)
                }
            }
        }
        upstream.start()

        val server = embeddedServer(
            Netty,
            environment = applicationEnvironment {
                config = MapApplicationConfig("legado.dataDir" to dir.absolutePath)
            },
            configure = { connector { port = 0 } },
        ) {
            module()
        }.start(wait = false)

        val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        var sseCall: okhttp3.Call? = null
        try {
            val port = server.engine.resolvedConnectors().single().port
            val apiBase = "http://127.0.0.1:$port"

            fun apiJson(method: String, path: String, body: Any? = null, authToken: String? = null, clientId: String? = null): Pair<Int, JsonObject> {
                val req = Request.Builder().url("$apiBase$path")
                    .apply {
                        authToken?.let { header("Authorization", "Bearer $it") }
                        clientId?.let { header("X-Client-Id", it) }
                        when (method) {
                            "GET" -> get()
                            "PUT" -> put(GSON.toJson(body ?: emptyMap<String, Any>()).toRequestBody(jsonMedia))
                            else -> post(GSON.toJson(body ?: emptyMap<String, Any>()).toRequestBody(jsonMedia))
                        }
                    }.build()
                http.newCall(req).execute().use { res ->
                    val text = res.body.string()
                    val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrElse { JsonObject() }
                    return res.code to parsed
                }
            }

            fun apiGet(path: String, authToken: String? = null, range: String? = null): Triple<Int, okhttp3.Headers, String> {
                val req = Request.Builder().url("$apiBase$path")
                    .apply {
                        authToken?.let { header("Authorization", "Bearer $it") }
                        range?.let { header("Range", it) }
                    }.get().build()
                http.newCall(req).execute().use { res ->
                    return Triple(res.code, res.headers, res.body.string())
                }
            }

            val (regCode, ownerReg) = apiJson("POST", "/api/auth/register", mapOf("username" to "direct-owner", "password" to "owner-pass"))
            assertEquals(200, regCode)
            val ownerToken = ownerReg["token"].asString

            val (setCode, _) = apiJson(
                "PUT",
                "/api/admin/settings",
                mapOf("privateNetworkAllowlist" to "127.0.0.1"),
                ownerToken,
            )
            assertEquals(200, setCode)

            val otherCreds = mapOf("username" to "direct_other", "password" to "other-pass")
            val (createOtherCode, _) = apiJson("POST", "/api/admin/users", otherCreds, ownerToken)
            assertEquals(200, createOtherCode)
            val (otherCode, otherReg) = apiJson("POST", "/api/auth/login", otherCreds)
            assertEquals(200, otherCode)
            val otherToken = otherReg["token"].asString

            val sourceObj = mapOf(
                "bookSourceUrl" to upstreamBase,
                "bookSourceName" to "DirectVideoSource",
                "loginUi" to "[]",
            )
            val (impCode, _) = apiJson("POST", "/api/sources/import", mapOf("text" to GSON.toJson(listOf(sourceObj))), ownerToken)
            assertEquals(200, impCode)
            val (_, _, listText) = apiGet("/api/sources", ownerToken)
            val sourceId = JsonParser.parseString(listText).asJsonArray.first().asJsonObject["id"].asLong

            // 1. Without an active SSE listener, openVideoPlayer falls back to openUrls
            val fallbackUrl = "$upstreamBase/clip.mp4"
            val (fbCode, fbResp) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer("$fallbackUrl", "Fallback Clip", false)"""),
                ownerToken,
            )
            assertEquals(200, fbCode)
            assertTrue(fbResp["ok"].asBoolean)
            val fbUrls = fbResp["openUrls"].asJsonArray.map { it.asString }
            assertEquals(listOf(fallbackUrl), fbUrls, "Without SSE listener, openVideoPlayer should fall back to openUrls")

            // 2. Connect real SSE stream for owner
            val clientTab = "tab-direct-1234"
            val events = Channel<JsonObject>(Channel.BUFFERED)
            val sseReady = kotlinx.coroutines.CompletableDeferred<Unit>()
            val call = http.newCall(
                Request.Builder()
                    .url("$apiBase/api/events?client=$clientTab")
                    .header("Authorization", "Bearer $ownerToken")
                    .get()
                    .build(),
            ).also { sseCall = it }
            val sseJob = async(Dispatchers.IO) {
                try {
                    call.execute().use { res ->
                        assertEquals(200, res.code)
                        sseReady.complete(Unit)
                        val src = res.body.source()
                        var evType = ""
                        val data = StringBuilder()
                        while (true) {
                            val line = src.readUtf8Line() ?: break
                            when {
                                line.startsWith("event:") -> evType = line.substringAfter(':').trim()
                                line.startsWith("data:") -> data.appendLine(line.substringAfter(':').trimStart())
                                line.isEmpty() -> {
                                    if (evType == "browser" && data.isNotEmpty()) {
                                        events.trySend(JsonParser.parseString(data.toString()).asJsonObject)
                                    }
                                    evType = ""
                                    data.clear()
                                }
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (!call.isCanceled()) throw e
                }
            }
            withTimeout(5_000) { sseReady.await() }
            kotlinx.coroutines.delay(100)

            // 2a. Dynamic .php HLS with custom headers via 3-arg java.openVideoPlayer
            val hlsTarget = """$upstreamBase/direct.php,{"headers":{"X-Direct-Play":"ok"}}"""
            val (hlsActCode, hlsActResp) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer(${GSON.toJson(hlsTarget)}, "Direct HLS Clip", false)"""),
                ownerToken,
                clientTab,
            )
            assertEquals(200, hlsActCode)
            assertTrue(hlsActResp["ok"].asBoolean)
            assertTrue(hlsActResp["openUrls"].asJsonArray.isEmpty, "Active SSE listener should intercept openVideoPlayer instead of openUrls")

            val hlsEvent = withTimeout(5_000) { events.receive() }
            assertEquals("video", hlsEvent["type"].asString)
            assertEquals("Direct HLS Clip", hlsEvent["title"].asString)
            assertEquals("DirectVideoSource", hlsEvent["sourceName"].asString)
            val hlsToken = hlsEvent["token"].asString

            val (infoCode, infoHeaders, infoText) = apiGet("/api/video/direct/$hlsToken/info", ownerToken)
            assertEquals(200, infoCode)
            assertTrue(infoHeaders["Cache-Control"].orEmpty().contains("no-store"))
            val hlsInfo = JsonParser.parseString(infoText).asJsonObject
            assertTrue(hlsInfo["hls"].asBoolean, "Dynamic .php HLS direct video must be detected as HLS")
            assertEquals("Direct HLS Clip", hlsInfo["title"].asString)
            assertEquals("DirectVideoSource", hlsInfo["sourceName"].asString)
            assertTrue(hlsInfo["progressKey"].asString.length == 24)
            val hlsSrc = assertNotNull(hlsInfo["src"]).asString
            assertNull("http://localhost$hlsSrc".toHttpUrl().queryParameter("token"))

            val (plCode, plHeaders, plBody) = apiGet(hlsSrc)
            assertEquals(200, plCode)
            assertTrue(plHeaders["Content-Type"].orEmpty().contains("mpegurl"))
            val segSrc = plBody.lineSequence().first { it.startsWith("/") }
            val (segCode, _, segBody) = apiGet(segSrc)
            assertEquals(200, segCode)
            assertEquals("DIRECT-HLS-SEG", segBody)

            // Cross-user isolation & ticket tampering checks
            val (crossCode, _, _) = apiGet("/api/video/direct/$hlsToken/info", otherToken)
            assertEquals(403, crossCode, "Other users must not access owner's direct video session")
            val tampered = "http://localhost$segSrc".toHttpUrl().newBuilder().setQueryParameter("u", "$upstreamBase/clip.mp4").build()
            val (tamperCode, _, _) = apiGet("${tampered.encodedPath}?${tampered.encodedQuery}")
            assertEquals(403, tamperCode, "Tampered child segment URL must be rejected")

            // 2b. MP4 Range playback via 2-arg java.openVideoPlayer
            val (mp4ActCode, _) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer("$upstreamBase/clip.mp4", "Direct MP4 Clip")"""),
                ownerToken,
                clientTab,
            )
            assertEquals(200, mp4ActCode)
            val mp4Event = withTimeout(5_000) { events.receive() }
            assertEquals("video", mp4Event["type"].asString)
            val mp4Token = mp4Event["token"].asString
            val (mp4InfoCode, _, mp4InfoText) = apiGet("/api/video/direct/$mp4Token/info", ownerToken)
            assertEquals(200, mp4InfoCode)
            val mp4Info = JsonParser.parseString(mp4InfoText).asJsonObject
            assertFalse(mp4Info["hls"].asBoolean)
            val mp4Src = mp4Info["src"].asString
            val (rangeCode, rangeHeaders, rangeBody) = apiGet(mp4Src, range = "bytes=2-5")
            assertEquals(206, rangeCode)
            assertEquals("bytes 2-5/13", rangeHeaders["Content-Range"])
            assertEquals("2345", rangeBody)

            // 2c. Inline Base64 M3U8 via java.openVideoPlayer
            val inlineDirect = "data:application/vnd.apple.mpegurl;base64," +
                Base64.getEncoder().encodeToString("#EXTM3U\n#EXTINF:1,\n$upstreamBase/inline-seg.ts\n#EXT-X-ENDLIST\n".toByteArray())
            val (inActCode, _) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer("$inlineDirect", "Inline Clip", true)"""),
                ownerToken,
                clientTab,
            )
            assertEquals(200, inActCode)
            val inEvent = withTimeout(5_000) { events.receive() }
            val inToken = inEvent["token"].asString
            val (inInfoCode, _, inInfoText) = apiGet("/api/video/direct/$inToken/info", ownerToken)
            assertEquals(200, inInfoCode)
            val inInfo = JsonParser.parseString(inInfoText).asJsonObject
            assertTrue(inInfo["hls"].asBoolean)
            val (_, _, inPlBody) = apiGet(inInfo["src"].asString)
            val inSegSrc = inPlBody.lineSequence().first { it.startsWith("/") }
            val (inSegCode, _, inSegBody) = apiGet(inSegSrc)
            assertEquals(200, inSegCode)
            assertEquals("INLINE-DIRECT-SEG", inSegBody)

            // 2c-bis. Relative and protocol-relative URLs in java.openVideoPlayer resolve against source key
            val (relActCode, _) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer("/clip.mp4", "Relative Clip")"""),
                ownerToken,
                clientTab,
            )
            assertEquals(200, relActCode)
            val relEvent = withTimeout(5_000) { events.receive() }
            val relToken = relEvent["token"].asString
            val (relInfoCode, _, relInfoText) = apiGet("/api/video/direct/$relToken/info", ownerToken)
            assertEquals(200, relInfoCode)
            val relInfo = JsonParser.parseString(relInfoText).asJsonObject
            assertFalse(relInfo["hls"].asBoolean)
            val (relDataCode, _, relData) = apiGet(relInfo["src"].asString)
            assertEquals(200, relDataCode)
            assertEquals("0123456789MP4", relData)

            val protoRel = upstreamBase.removePrefix("http:") + "/clip.mp4"
            val (prActCode, _) = apiJson(
                "POST",
                "/api/sources/$sourceId/action",
                mapOf("action" to """java.openVideoPlayer("$protoRel", "ProtoRel Clip")"""),
                ownerToken,
                clientTab,
            )
            assertEquals(200, prActCode)
            val prEvent = withTimeout(5_000) { events.receive() }
            val prToken = prEvent["token"].asString
            val (prInfoCode, _, prInfoText) = apiGet("/api/video/direct/$prToken/info", ownerToken)
            assertEquals(200, prInfoCode)
            val prInfo = JsonParser.parseString(prInfoText).asJsonObject
            val (prDataCode, _, prData) = apiGet(prInfo["src"].asString)
            assertEquals(200, prDataCode)
            assertEquals("0123456789MP4", prData)

            // 2d. Password change invalidates issued direct playback tickets
            val (pwCode, _) = apiJson(
                "POST",
                "/api/auth/password",
                mapOf("oldPassword" to "owner-pass", "newPassword" to "owner-pass-2"),
                ownerToken,
            )
            assertEquals(200, pwCode)
            val (revokedCode, _, _) = apiGet(mp4Src)
            assertEquals(403, revokedCode, "Changing password must invalidate direct video tickets")

            call.cancel()
            sseJob.cancel()
        } finally {
            sseCall?.cancel()
            server.stop(0, 1000)
            ChallengeSolver.scope = prevScope
            SourceHelp.videoPlayerHandler = prevVideoHandler
            SourceVerificationHelp.handler = prevVerifyHandler
            upstream.stop(0)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun sourceUiJsPutAndGetPersistPerUserAndShareWithSourceGet() {
        val prevScope = ChallengeSolver.scope
        val prevVideoHandler = SourceHelp.videoPlayerHandler
        val prevVerifyHandler = SourceVerificationHelp.handler
        val dir = Files.createTempDirectory("source-ui-vars-").toFile()
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                suspend fun post(path: String, body: Any, tok: String? = null): JsonObject = client.request(path) {
                    method = HttpMethod.Post
                    tok?.let { bearerAuth(it) }
                    contentType(ContentType.Application.Json)
                    setBody(GSON.toJson(body))
                }.let { res ->
                    assertEquals(HttpStatusCode.OK, res.status, path)
                    JsonParser.parseString(res.bodyAsText()).asJsonObject
                }

                val adminToken = post("/api/auth/register", mapOf("username" to "vars_admin", "password" to "pass1234"))["token"].asString
                val readerCreds = mapOf("username" to "vars_reader", "password" to "pass1234")
                post("/api/admin/users", readerCreds, adminToken)
                val readerToken = post("/api/auth/login", readerCreds)["token"].asString

                val source = mapOf(
                    "bookSourceUrl" to "https://vars.fixture.test",
                    "bookSourceName" to "VarsSource",
                    "loginUrl" to """
                        function setLineA() { java.put('selectedHost', 'https://line-a.fixture.test'); return java.get('selectedHost'); }
                        function setLineB() { java.put('selectedHost', 'https://line-b.fixture.test'); return source.get('selectedHost'); }
                        function readLine() { return java.get('selectedHost') + '|' + source.get('selectedHost'); }
                    """.trimIndent(),
                    "loginUi" to GSON.toJson(
                        listOf(
                            mapOf("name" to "A", "type" to "button", "action" to "setLineA()"),
                            mapOf("name" to "B", "type" to "button", "action" to "setLineB()"),
                            mapOf("name" to "R", "type" to "button", "action" to "readLine()"),
                        )
                    ),
                )
                post("/api/sources/import", mapOf("text" to GSON.toJson(listOf(source))), adminToken)
                val adminList = client.get("/api/sources?management=true") { bearerAuth(adminToken) }.let {
                    JsonParser.parseString(it.bodyAsText()).asJsonArray
                }
                val privId = adminList.first().asJsonObject["id"].asLong
                val preview = post("/api/sources/public-sync/preview", mapOf("ids" to listOf(privId), "mode" to "incremental"), adminToken)
                post("/api/sources/public-sync", mapOf("ids" to listOf(privId), "mode" to "incremental", "revision" to preview["revision"].asString), adminToken)

                val readerList = client.get("/api/sources") { bearerAuth(readerToken) }.let {
                    JsonParser.parseString(it.bodyAsText()).asJsonArray
                }
                val pubId = readerList.first().asJsonObject["id"].asLong

                // Admin sets line A via java.put -> readable via both java.get and source.get
                val aSet = post("/api/sources/$privId/action", mapOf("action" to "setLineA()"), adminToken)
                assertTrue(aSet["ok"].asBoolean)
                assertEquals("https://line-a.fixture.test", aSet["result"].asString)
                val aRead = post("/api/sources/$privId/action", mapOf("action" to "readLine()"), adminToken)
                assertEquals("https://line-a.fixture.test|https://line-a.fixture.test", aRead["result"].asString)

                // Reader (canAddSource=false) does NOT see admin's variable, and can set/read their own via declared button
                val rBefore = post("/api/sources/$pubId/action", mapOf("action" to "readLine()"), readerToken)
                assertEquals("|", rBefore["result"].asString)
                val rSet = post("/api/sources/$pubId/action", mapOf("action" to "setLineB()"), readerToken)
                assertTrue(rSet["ok"].asBoolean)
                assertEquals("https://line-b.fixture.test", rSet["result"].asString)
                val rRead = post("/api/sources/$pubId/action", mapOf("action" to "readLine()"), readerToken)
                assertEquals("https://line-b.fixture.test|https://line-b.fixture.test", rRead["result"].asString)
            }
        } finally {
            ChallengeSolver.scope = prevScope
            SourceHelp.videoPlayerHandler = prevVideoHandler
            SourceVerificationHelp.handler = prevVerifyHandler
            dir.deleteRecursively()
        }
    }
}
