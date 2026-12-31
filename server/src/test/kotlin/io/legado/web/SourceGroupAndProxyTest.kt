package io.legado.web

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.legado.app.data.entities.BookSource
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.BookSources
import io.legado.web.db.DatabaseFactory
import io.legado.web.db.Settings
import io.legado.web.db.Users
import io.legado.web.security.NetworkGuard
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import io.legado.web.service.SubscriptionRequest
import io.legado.web.service.SubscriptionService
import io.legado.web.service.UserService
import io.legado.web.webview.BrowserContexts
import io.legado.web.webview.RemoteBrowserManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceGroupAndProxyTest {

    @Test
    fun batchGroupsMergesRemovesDeduplicatesAndSkipsReadonlyPublicSources() = runBlocking {
        val file = Files.createTempFile("source-groups-batch-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        transaction(DatabaseFactory.database) {
            Settings.insert {
                it[Settings.key] = SettingService.ALLOW_USER_SOURCES
                it[Settings.value] = "true"
            }
        }
        val (adminId, userId) = transaction(DatabaseFactory.database) {
            val a = Users.insertAndGetId {
                it[username] = "grp-admin"
                it[passwordHash] = "unused"
                it[role] = "admin"
                it[createdAt] = 0
            }.value
            val u = Users.insertAndGetId {
                it[username] = "grp-user"
                it[passwordHash] = "unused"
                it[role] = "user"
                it[createdAt] = 0
            }.value
            a to u
        }
        val settings = SettingService()
        val sources = SourceService(settings, UserService(settings))
        val admin = UserPrincipal(adminId, "grp-admin", "admin")
        val user = UserPrincipal(userId, "grp-user", "user")

        sources.import(
            user,
            listOf(
                BookSource(bookSourceUrl = "https://s1.example", bookSourceName = "S1", bookSourceGroup = "杂乱A,保留"),
                BookSource(bookSourceUrl = "https://s2.example", bookSourceName = "S2", bookSourceGroup = "杂乱B,精品"),
                BookSource(bookSourceUrl = "https://s3.example", bookSourceName = "S3", bookSourceGroup = "杂乱A,杂乱B"),
            ),
            isPublic = false,
        )
        // Seed a readonly public source owned by admin sharing the same messy group.
        transaction(DatabaseFactory.database) {
            val pub = BookSource(bookSourceUrl = "https://pub.example", bookSourceName = "Pub", bookSourceGroup = "杂乱A")
            BookSources.insert {
                it[ownerId] = admin.id
                it[url] = pub.bookSourceUrl
                it[name] = pub.bookSourceName
                it[groupName] = pub.bookSourceGroup
                it[json] = io.legado.app.utils.GSON.toJson(pub)
                it[isPublic] = true
                it[createdAt] = 0
            }
        }

        // Batch merge: user's 3 sources updated, admin's public source skipped; target deduplicated.
        val merged = sources.batchGroups(user, listOf("杂乱A", "杂乱B"), "merge", "精品")
        assertEquals(3, merged.changed)
        assertEquals(1, merged.skipped)

        val byUrlAfterMerge = sources.list(user).associateBy { it.bookSourceUrl }
        assertEquals("精品,保留", byUrlAfterMerge["https://s1.example"]?.bookSourceGroup)
        assertEquals("精品", byUrlAfterMerge["https://s2.example"]?.bookSourceGroup)
        assertEquals("精品", byUrlAfterMerge["https://s3.example"]?.bookSourceGroup)
        assertEquals("杂乱A", byUrlAfterMerge["https://pub.example"]?.bookSourceGroup)

        // Batch remove: clears multiple groups cleanly, setting empty group to null.
        val removed = sources.batchGroups(user, listOf("精品", "保留"), "remove", null)
        assertEquals(3, removed.changed)
        assertEquals(0, removed.skipped)
        val byUrlAfterRemove = sources.list(user).associateBy { it.bookSourceUrl }
        assertNull(byUrlAfterRemove["https://s1.example"]?.bookSourceGroup)
        assertNull(byUrlAfterRemove["https://s2.example"]?.bookSourceGroup)
        assertNull(byUrlAfterRemove["https://s3.example"]?.bookSourceGroup)

        // Validation guards.
        assertFailsWith<BadRequestException> { sources.batchGroups(user, emptyList(), "remove", null) }
        assertFailsWith<BadRequestException> { sources.batchGroups(user, listOf("A"), "merge", " ") }
        assertFailsWith<BadRequestException> { sources.batchGroups(user, listOf("A"), "merge", "A,B") }
        assertFailsWith<BadRequestException> { sources.batchGroups(user, listOf("A"), "unknown", null) }
    }

    @Test
    fun subscriptionGroupPolicyAppliesAcrossInitialSyncAndRefresh() = runBlocking {
        val file = Files.createTempFile("sub-group-policy-", ".db").toFile().apply { deleteOnExit() }
        NetworkGuard.resetForTests()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val payload = """
            [
              {"bookSourceUrl":"https://feed-a.example","bookSourceName":"FeedA","bookSourceGroup":"上游杂乱1,失效校验,临时"},
              {"bookSourceUrl":"https://feed-b.example","bookSourceName":"FeedB","bookSourceGroup":"上游杂乱2"}
            ]
        """.trimIndent().toByteArray()
        server.createContext("/sources.json") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val uid = transaction(DatabaseFactory.database) {
                Settings.insert {
                    it[Settings.key] = SettingService.ALLOW_USER_SOURCES
                    it[Settings.value] = "true"
                }
                Users.insertAndGetId {
                    it[username] = "sub-owner"
                    it[passwordHash] = "unused"
                    it[role] = "user"
                    it[createdAt] = 0
                }.value
            }
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val subs = SubscriptionService(sources)
            val user = UserPrincipal(uid, "sub-owner", "user")
            val link = "http://127.0.0.1:${server.address.port}/sources.json"

            // 1. replace with blank customGroup falls back to subscription name.
            val subId = subs.create(user, "优质合集", link, false, true, groupMode = "replace", customGroup = null)
            val created = subs.list(user).single()
            assertEquals("replace", created.groupMode)
            assertNull(created.customGroup)
            assertEquals(setOf("优质合集"), sources.list(user).map { it.bookSourceGroup }.toSet())

            // 2. update to explicit customGroup and refresh: overrides upstream messy groups cleanly.
            subs.update(user, subId, SubscriptionRequest("优质合集", link, false, true, groupMode = "replace", customGroup = "精选书源"))
            subs.refresh(user, subId)
            assertEquals(setOf("精选书源"), sources.list(user).map { it.bookSourceGroup }.toSet())

            // 3. update to clear and refresh: removes all upstream groups.
            subs.update(user, subId, SubscriptionRequest("优质合集", link, false, true, groupMode = "clear", customGroup = null))
            subs.refresh(user, subId)
            assertEquals(setOf<String?>(null), sources.list(user).map { it.bookSourceGroup }.toSet())

            // 4. update to keep and refresh: restores upstream groups.
            subs.update(user, subId, SubscriptionRequest("优质合集", link, false, true, groupMode = "keep", customGroup = null))
            subs.refresh(user, subId)
            val groupsByUrl = sources.list(user).associate { it.bookSourceUrl to it.bookSourceGroup }
            assertEquals("上游杂乱1,失效校验,临时", groupsByUrl["https://feed-a.example"])
            assertEquals("上游杂乱2", groupsByUrl["https://feed-b.example"])
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun adminProxyTestEnforcesAuthNetworkGuardAndTcpConnectivity() = runBlocking {
        val dir = Files.createTempDirectory("proxy-test-route-").toFile()
        val environment = applicationEnvironment {
            config = MapApplicationConfig("legado.dataDir" to dir.absolutePath)
        }
        val app = embeddedServer(Netty, environment = environment, configure = {
            connector {
                host = "127.0.0.1"
                port = 0
            }
        }) {
            module()
        }
        val listener = ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            while (!listener.isClosed) {
                runCatching { listener.accept().close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            app.start()
            val port = app.engine.resolvedConnectors().single().port
            val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

            fun callApi(path: String, body: String, token: String? = null, method: String = "POST"): HttpResponse<String> {
                val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .apply { if (token != null) header("Authorization", "Bearer $token") }
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .build()
                return http.send(req, HttpResponse.BodyHandlers.ofString())
            }

            // Register admin and create a normal user.
            val adminRes = callApi("/api/auth/register", """{"username":"proxy-admin","password":"password123"}""")
            assertEquals(200, adminRes.statusCode())
            val adminToken = JsonParser.parseString(adminRes.body()).asJsonObject["token"].asString

            assertEquals(200, callApi("/api/admin/users", """{"username":"proxy-user","password":"password123"}""", adminToken).statusCode())
            val userRes = callApi("/api/auth/login", """{"username":"proxy-user","password":"password123"}""")
            assertEquals(200, userRes.statusCode())
            val userToken = JsonParser.parseString(userRes.body()).asJsonObject["token"].asString

            // Non-admin rejected with 403.
            val forbidden = callApi("/api/admin/proxy/test", """{"url":"socks5://127.0.0.1:${listener.localPort}"}""", userToken)
            assertEquals(403, forbidden.statusCode())

            // Malformed proxy URL rejected with 400.
            val badUrl = callApi("/api/admin/proxy/test", """{"url":"ftp://example.com:21"}""", adminToken)
            assertEquals(400, badUrl.statusCode())

            // Local loopback proxy blocked until added to privateNetworkAllowlist, with clear guidance.
            val blocked = callApi("/api/admin/proxy/test", """{"url":"socks5://127.0.0.1:${listener.localPort}"}""", adminToken)
            assertEquals(400, blocked.statusCode())
            assertTrue(blocked.body().contains("允许访问的内网地址"), "Expected private-network allowlist hint: ${blocked.body()}")

            // Allowlist 127.0.0.1 and verify TCP handshake succeeds with timing.
            val saveSettings = callApi("/api/admin/settings", """{"privateNetworkAllowlist":"127.0.0.1"}""", adminToken, "PUT")
            assertEquals(200, saveSettings.statusCode())
            val ok = callApi("/api/admin/proxy/test", """{"url":"socks5://127.0.0.1:${listener.localPort}"}""", adminToken)
            assertEquals(200, ok.statusCode(), ok.body())
            val json = JsonParser.parseString(ok.body()).asJsonObject
            assertEquals("socks5", json["type"].asString)
            assertEquals("127.0.0.1", json["host"].asString)
            assertEquals(listener.localPort, json["port"].asInt)
            assertTrue(json["ms"].asLong >= 0)
        } finally {
            runCatching { listener.close() }
            acceptThread.interrupt()
            app.stop(0, 5_000)
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun remoteSessionTracksEngineAndVerifiedHintTransitions() = runBlocking {
        val ctxSeq = AtomicInteger()
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                get("/json/version") {
                    val p = call.request.local.localPort
                    call.respondText("""{"webSocketDebuggerUrl":"ws://127.0.0.1:$p/devtools/browser/test"}""")
                }
                webSocket("/devtools/browser/test") {
                    suspend fun reply(req: JsonObject, res: JsonObject = JsonObject()) {
                        send(Frame.Text(JsonObject().apply {
                            add("id", req.get("id"))
                            add("result", res)
                        }.toString()))
                    }
                    suspend fun emit(method: String, params: JsonObject) {
                        send(Frame.Text(JsonObject().apply {
                            addProperty("sessionId", "session-1")
                            addProperty("method", method)
                            add("params", params)
                        }.toString()))
                    }
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val req = JsonParser.parseString(frame.readText()).asJsonObject
                        val method = req.get("method").asString
                        when (method) {
                            "Target.createBrowserContext" -> reply(req, JsonObject().apply { addProperty("browserContextId", "ctx-${ctxSeq.incrementAndGet()}") })
                            "Target.createTarget" -> reply(req, JsonObject().apply { addProperty("targetId", "target-main") })
                            "Target.attachToTarget" -> reply(req, JsonObject().apply { addProperty("sessionId", "session-1") })
                            "Page.navigate" -> {
                                reply(req)
                                emit("Network.responseReceived", JsonObject().apply {
                                    addProperty("frameId", "target-main")
                                    addProperty("type", "Document")
                                    add("response", JsonObject().apply {
                                        addProperty("status", 403)
                                        addProperty("url", "https://verify.example/page")
                                        add("headers", JsonObject().apply { addProperty("cf-mitigated", "challenge") })
                                    })
                                })
                                delay(40)
                                emit("Network.responseReceived", JsonObject().apply {
                                    addProperty("frameId", "target-main")
                                    addProperty("type", "Document")
                                    add("response", JsonObject().apply {
                                        addProperty("status", 200)
                                        addProperty("url", "https://verify.example/page")
                                    })
                                })
                            }
                            else -> reply(req)
                        }
                    }
                }
            }
        }.start(false)
        val dir = Files.createTempDirectory("remote-verified-hint-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val manager = RemoteBrowserManager(
            cdp = { "http://127.0.0.1:$port" },
            contexts = BrowserContexts(dir.resolve("contexts")),
            usingCloak = true,
        )
        try {
            withTimeout(8_000) {
                val session = manager.open(RemoteBrowserManager.OpenRequest(method = "GET", url = "https://verify.example/page"))
                assertEquals("cloak", session.engine)
                val seen = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
                val collector = launch {
                    session.events.collect { seen.add(it) }
                }
                val deadline = System.currentTimeMillis() + 3_000
                while (!session.verifiedHint && System.currentTimeMillis() < deadline) {
                    delay(20)
                }
                assertTrue(session.everChallenged)
                assertTrue(session.verifiedHint, "403 -> 200 transition must set verifiedHint=true")
                assertFalse(session.challenge)
                assertTrue(seen.any { it.first == "verified" && it.second == "1" } || session.verifiedHint)
                collector.cancel()
                session.close()
            }
        } finally {
            manager.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun parseExploreKindsToleratesTrailingCommasAndRejectsGarbage() {
        val withTrailingComma = """
            [
              {"title":"玄幻","url":"/cat/1"},
              {"title":"都市","url":"/cat/2"},
            ]
        """.trimIndent()
        val parsed = io.legado.app.help.source.parseExploreKindsJson(withTrailingComma)
        assertEquals(listOf("玄幻", "都市"), parsed.map { it.title })
        assertEquals(listOf("/cat/1", "/cat/2"), parsed.map { it.url })

        assertFailsWith<Exception> {
            io.legado.app.help.source.parseExploreKindsJson("[,,,]")
        }
    }

    @Test
    fun rewriteHlsPlaylistDistinguishesDrmAndAllowsInlineAesKeyDataUri() {
        val drmM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="uri:skd://abcdef",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:5.0,
            https://cdn.example/seg0.m4s
        """.trimIndent()
        val drmErr = assertFailsWith<BadRequestException> {
            io.legado.web.service.rewriteHlsPlaylist(drmM3u8) { it }
        }
        assertTrue(drmErr.message?.contains("DRM") == true, "Expected clear DRM error, got: ${drmErr.message}")

        val inlineAesM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-KEY:METHOD=AES-128,URI="data:application/octet-stream;base64,AAAAAAAAAAAAAAAAAAAAAA=="
            #EXTINF:4.0,
            seg1.ts
        """.trimIndent()
        val rewritten = io.legado.web.service.rewriteHlsPlaylist(inlineAesM3u8) { raw -> "https://proxy.example/$raw" }
        assertTrue(rewritten.contains("""URI="data:application/octet-stream;base64,AAAAAAAAAAAAAAAAAAAAAA==""""))
        assertTrue(rewritten.contains("https://proxy.example/seg1.ts"))
    }

    @Test
    fun disguisedTsHeaderStrippingSupportsOpenStartRangeAndProtectsBoundedRange() {
        assertTrue(io.legado.web.service.shouldStripDisguisedTsHeader(true, null, 200, null))
        assertTrue(io.legado.web.service.shouldStripDisguisedTsHeader(true, "bytes=0-", 200, null))
        assertTrue(io.legado.web.service.shouldStripDisguisedTsHeader(true, "bytes=0-", 206, "bytes 0-9999/10000"))
        assertFalse(io.legado.web.service.shouldStripDisguisedTsHeader(true, "bytes=0-1023", 206, "bytes 0-1023/10000"))
        assertFalse(io.legado.web.service.shouldStripDisguisedTsHeader(true, "bytes=1024-", 206, "bytes 1024-9999/10000"))
        assertFalse(io.legado.web.service.shouldStripDisguisedTsHeader(false, "bytes=0-", 206, "bytes 0-9999/10000"))
        assertFalse(io.legado.web.service.shouldStripDisguisedTsHeader(true, "bytes=0-", 206, "bytes 100-9999/10000"))
    }
}
