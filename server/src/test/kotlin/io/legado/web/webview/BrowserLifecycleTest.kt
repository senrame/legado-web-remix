package io.legado.web.webview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.WebViewProvider
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.auth.AUTH_JWT
import io.legado.web.routes.browserRoutes
import io.legado.web.security.NetworkGuard
import io.legado.web.service.BrowserBridge
import io.legado.web.service.ProgressEvents
import io.legado.web.service.SettingService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserLifecycleTest {
    private fun fakeBrowser(
        opened: AtomicInteger,
        beforeDispose: suspend (String) -> Unit = {},
        commandHandled: suspend DefaultWebSocketServerSession.(String, JsonObject) -> Boolean = { _, _ -> false },
        configure: Application.() -> Unit = {},
    ) = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                get("/json/version") {
                    val port = call.request.local.localPort
                    call.respondText("""{"webSocketDebuggerUrl":"ws://localhost:$port/devtools/browser/test"}""")
                }
                webSocket("/devtools/browser/test") {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val request = JsonParser.parseString(frame.readText()).asJsonObject
                         val method = request.get("method").asString
                         if (commandHandled(method, request)) continue
                        if (method == "Target.disposeBrowserContext") {
                            beforeDispose(request.getAsJsonObject("params").get("browserContextId").asString)
                        }
                        val result = JsonObject().apply {
                            when (method) {
                                "Target.createBrowserContext" -> addProperty("browserContextId", "ctx-${opened.incrementAndGet()}")
                                "Target.createTarget" -> addProperty("targetId", "target")
                                "Target.attachToTarget" -> addProperty("sessionId", "session")
                                "Runtime.evaluate" -> add("result", JsonObject().apply { addProperty("value", "false") })
                                "Network.getCookies" -> add("cookies", com.google.gson.JsonArray())
                            }
                        }
                        val response = JsonObject().apply { add("id", request.get("id")); add("result", result) }
                        send(Frame.Text(response.toString()))
                        if (method == "Page.navigate") send(Frame.Text("""{"sessionId":"session","method":"Page.loadEventFired","params":{}}"""))
                    }
                }
            }
            configure()
         }.start(false)

    @Test
    fun rssPlaybackUsesFixedIsolatedProxyWithNetworkGuardEnabled() = runBlocking<Unit> {
        val article = "https://rss-fixture.invalid/article".toHttpUrl()
        val media = "https://rss-fixture.invalid/video.mp4"
        val html = """<video src="$media"></video>"""
        val context = CompletableDeferred<JsonObject>()
        val fulfilled = CompletableDeferred<JsonObject>()
        val offline = CompletableDeferred<Boolean>()
        val disposed = CompletableDeferred<String>()
        val dir = Files.createTempDirectory("rss-playback-browser-").toFile()
        val server = fakeBrowser(AtomicInteger(), beforeDispose = { disposed.complete(it) }, commandHandled = { method, request ->
            val params = request.getAsJsonObject("params")
            suspend fun reply(result: JsonObject = JsonObject()) {
                val response = JsonObject().apply { add("id", request["id"]); add("result", result) }
                send(Frame.Text(response.toString()))
            }
            when (method) {
                "Target.createBrowserContext" -> { context.complete(params); false }
                "Network.emulateNetworkConditions" -> { offline.complete(params["offline"].asBoolean); false }
                "Browser.getVersion" -> {
                    reply(JsonObject().apply { addProperty("product", "HeadlessChrome/152.0.0.0") })
                    true
                }
                "Page.navigate" -> {
                    reply()
                    send(Frame.Text("""
                        {"sessionId":"session","method":"Fetch.requestPaused","params":{
                            "requestId":"document","frameId":"target","resourceType":"Document","request":{"url":${params["url"]}}
                        }}
                    """.trimIndent()))
                    true
                }
                "Fetch.fulfillRequest" -> {
                    fulfilled.complete(params)
                    reply()
                    send(Frame.Text("""{"sessionId":"session","method":"Page.domContentEventFired","params":{}}"""))
                    true
                }
                "Runtime.evaluate" -> {
                    reply(JsonObject().apply {
                        add("result", JsonObject().apply {
                            if (params["expression"].asString == "window.__rssResolve(1, 1, 1)") addProperty("value", "1\n$media")
                        })
                    })
                    true
                }
                else -> false
            }
        })
        val file = dir.resolve("contexts")
        val port = server.engine.resolvedConnectors().single().port
        val provider = CdpWebViewProvider({ "http://127.0.0.1:$port" }, BrowserContexts(file))
        NetworkGuard.configure { "" }
        try {
            withTimeout(8_000) {
                val playback = RssPlayerBrowser { provider }.resolve(RssPlayerBrowser.Page(article, html, false, null, null, null), 1)
                assertEquals(RssPlayerBrowser.Playback(media, 1), playback)
                val options = context.await()
                assertEquals("http://127.0.0.1:9", options["proxyServer"].asString)
                assertEquals("<-loopback>", options["proxyBypassList"].asString)
                assertTrue(offline.await())
                val response = fulfilled.await()
                assertEquals(200, response["responseCode"].asInt)
                assertEquals(html, Base64.getDecoder().decode(response["body"].asString).decodeToString())
                assertEquals("ctx-1", disposed.await())
                assertEquals("", file.readText())
            }
        } finally {
            NetworkGuard.resetForTests()
            provider.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun externalPrivateProxyIsRejectedBeforeCdpAcquisition() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("browser-proxy-guard-").toFile()
        val provider = CdpWebViewProvider({ error("CDP acquisition must not start") }, BrowserContexts(dir.resolve("contexts")))
        NetworkGuard.configure { "" }
        try {
            assertFailsWith<NetworkGuard.BlockedException> {
                provider.load(WebViewProvider.Request(null, null, null, null, proxyServer = "http://127.0.0.1:9"))
            }
        } finally {
            NetworkGuard.resetForTests()
            provider.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun peerCloseSettlesPendingCommandsAndRejectsNewCommands() = runBlocking<Unit> {
        val received = CompletableDeferred<Unit>()
        val server = fakeBrowser(AtomicInteger(), commandHandled = { method, _ ->
            when (method) {
                "Fixture.wait" -> { received.complete(Unit); true }
                "Fixture.close" -> { close(CloseReason(CloseReason.Codes.NORMAL, "fixture")); true }
                else -> false
            }
        })
        val port = server.engine.resolvedConnectors().single().port
        val conn = CdpWebViewProvider.CdpConnection("ws://127.0.0.1:$port/devtools/browser/test")
        try {
            withTimeout(5_000) {
                conn.awaitOpen()
                val waiting = async { runCatching { conn.send("Fixture.wait") } }
                received.await()
                conn.sendAsync("Fixture.close", JsonObject())
                assertTrue(waiting.await().exceptionOrNull() is IllegalStateException)
                assertFalse(conn.isOpen)
                assertFailsWith<IllegalStateException> { conn.send("Fixture.afterClose") }
            }
        } finally {
            conn.close()
            server.stop(0, 1000)
        }
    }

    @Test
    fun replacingAnEndpointSettlesCommandsOnTheStaleConnection() = runBlocking<Unit> {
        val received = CompletableDeferred<Unit>()
        val first = fakeBrowser(AtomicInteger(), commandHandled = { method, _ ->
            if (method == "Fixture.wait") { received.complete(Unit); true } else false
        })
        val second = fakeBrowser(AtomicInteger())
        val dir = Files.createTempDirectory("browser-reconnect-").toFile()
        var endpoint = "http://127.0.0.1:${first.engine.resolvedConnectors().single().port}"
        val manager = BrowserConnection({ endpoint }, BrowserContexts(dir.resolve("contexts")))
        try {
            withTimeout(8_000) {
                val (stale) = manager.acquire()
                try {
                    val waiting = async { runCatching { stale.send("Fixture.wait") } }
                    received.await()
                    endpoint = "http://127.0.0.1:${second.engine.resolvedConnectors().single().port}"
                    val (fresh) = manager.acquire()
                    try {
                        assertTrue(waiting.await().isFailure)
                        assertFalse(stale.isOpen)
                        assertTrue(fresh.isOpen)
                        fresh.send("Fixture.ready")
                    } finally { manager.release() }
                } finally { manager.release() }
            }
        } finally {
            manager.close()
            first.stop(0, 1000)
            second.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun remoteSessionSettlesWhenItsBrowserDisconnects() = runBlocking {
        val disconnect = CompletableDeferred<Unit>()
        val server = fakeBrowser(AtomicInteger(), commandHandled = { method, request ->
            if (method == "Page.navigate") {
                send(Frame.Text("""{"id":${request["id"]},"result":{}}"""))
                disconnect.await()
                close(CloseReason(CloseReason.Codes.NORMAL, "fixture"))
                true
            } else false
        })
        val dir = Files.createTempDirectory("browser-session-close-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val manager = RemoteBrowserManager({ "http://127.0.0.1:$port" }, BrowserContexts(dir.resolve("contexts")))
        try {
            withTimeout(8_000) {
                val session = manager.open(RemoteBrowserManager.OpenRequest("GET", "http://127.0.0.1:$port/fixture"))
                disconnect.complete(Unit)
                session.awaitClosed()
                assertTrue(session.isClosed)
                session.close()
            }
        } finally {
            disconnect.complete(Unit)
            manager.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedDisposalIsRetriedOnTheNextConnection() = runBlocking {
        val fail = AtomicBoolean(true)
        val disposed = mutableListOf<String>()
        val server = fakeBrowser(AtomicInteger(), beforeDispose = { synchronized(disposed) { disposed.add(it) } },
            commandHandled = { method, request ->
                if (method == "Target.disposeBrowserContext" && fail.getAndSet(false)) {
                    send(Frame.Text("""{"id":${request["id"]},"error":{"message":"fixture disposal failure"}}"""))
                    true
                } else false
            })
        val dir = Files.createTempDirectory("browser-disposal-").toFile()
        val file = dir.resolve("contexts")
        val port = server.engine.resolvedConnectors().single().port
        val provider = CdpWebViewProvider({ "http://127.0.0.1:$port" }, BrowserContexts(file))
        val request = WebViewProvider.Request(null, null, null, null)
        try {
            withTimeout(8_000) {
                provider.withPage(request) { _, _, _ -> Unit }
                assertTrue(file.readText().contains("ctx-1"))
                provider.withPage(request) { _, _, _ -> Unit }
                assertEquals(listOf("ctx-1", "ctx-2"), synchronized(disposed) { disposed.toList() })
                assertEquals("", file.readText())
            }
        } finally {
            provider.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun eventStreamRegisteredDuringOldChannelCloseKeepsReceivingEvents() = runBlocking {
        val bridge = BrowserBridge()
        val old = bridge.register(10, "same-tab")
        val closing = java.util.concurrent.CountDownLatch(1)
        val allowClose = java.util.concurrent.CountDownLatch(1)
        old.invokeOnClose {
            closing.countDown()
            check(allowClose.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        val unregister = async(Dispatchers.IO) { bridge.unregister(10, old) }
        var replacement: kotlinx.coroutines.channels.Channel<String>? = null
        try {
            assertTrue(closing.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val current = bridge.register(10, "same-tab").also { replacement = it }
            allowClose.countDown()
            unregister.await()
            bridge.unregister(10, old)
            assertTrue(bridge.hasListener(10))
            bridge.notifyLoginExpired(10, "same-tab", "fixture.test")
            assertTrue(withTimeout(2_000) { current.receive() }.contains("fixture.test"))
        } finally {
            allowClose.countDown()
            replacement?.let { bridge.unregister(10, it) }
        }
        assertFalse(bridge.hasListener(10))
    }

    @Test
    fun completionWaitsForDisposalAndQueuedCancellationDoesNotOpenAnotherPage() = runBlocking {
        val disposing = CompletableDeferred<Unit>()
        val allowDispose = CompletableDeferred<Unit>()
        val opened = AtomicInteger()
        val server = fakeBrowser(opened, beforeDispose = { id ->
            if (id == "ctx-1") {
                disposing.complete(Unit)
                allowDispose.await()
            }
        })
        val dir = Files.createTempDirectory("browser-lifecycle-").toFile()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:$dir/test.db", "", "", 1))
        val settings = SettingService()
        val port = server.engine.resolvedConnectors().single().port
        settings.update(mapOf(SettingService.BROWSER_CDP to "http://localhost:$port"))
        settings.update(mapOf(SettingService.CLOAK_BROWSER_CDP to "http://localhost:$port", SettingService.CLOAK_BROWSER_SITES to "example.com"))
        val router = BrowserRouter(settings, BrowserContexts(dir.resolve("contexts")))
        val bridge = BrowserBridge().apply { browserRouter = router; remoteEnabled = { true } }
        val events = bridge.register(1, null)
        val source = BookSource().apply { bookSourceUrl = "https://example.com"; bookSourceName = "test" }
        fun launchRequest() = async(Dispatchers.IO) {
            EngineContext.with(EngineContext(1)) { bridge.getVerificationResult(source, "https://example.com", "test", true, null) }
        }
        try {
            withTimeout(15_000) {
                val first = launchRequest()
                val firstToken = JsonParser.parseString(events.receive()).asJsonObject.get("token").asString
                bridge.awaitRemote(1, firstToken) {}
                val second = launchRequest()
                val secondToken = JsonParser.parseString(events.receive()).asJsonObject.get("token").asString
                bridge.submit(1, secondToken, BrowserBridge.BrowserResult(cancel = true))
                second.await()
                val completing = async { bridge.submit(1, firstToken, BrowserBridge.BrowserResult()) }
                disposing.await()
                assertFalse(completing.isCompleted)
                assertEquals(1, opened.get())
                val cloak = async {
                    router.load(WebViewProvider.Request("https://example.com", null, null, null))
                }
                val chromium = async { router.load(WebViewProvider.Request("https://other.example", null, null, null)) }
                assertEquals("false", chromium.await().body)
                assertFalse(cloak.isCompleted)
                assertEquals(2, opened.get())
                allowDispose.complete(Unit)
                completing.await()
                first.await()
                assertEquals("false", cloak.await().body)
                assertFailsWith<io.legado.web.auth.NotFoundException> { bridge.remoteSession(1, firstToken) }
                assertEquals(3, opened.get())
            }
        } finally {
            allowDispose.complete(Unit)
            bridge.unregister(1, events)
            router.close()
            server.stop(0, 1000)
        }
    }

    @Test
    fun screenDisconnectReleasesTheQueueUnlessTheEventStreamIsStillOpen() = runBlocking {
        val dir = Files.createTempDirectory("browser-screen-").toFile()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:$dir/test.db", "", "", 1))
        val settings = SettingService()
        val router = BrowserRouter(settings, BrowserContexts(dir.resolve("contexts")))
        val bridge = BrowserBridge().apply { browserRouter = router; remoteEnabled = { true } }
        val algorithm = Algorithm.HMAC256("local-screen-fixture")
        val token = JWT.create().withSubject("1").sign(algorithm)
        val server = fakeBrowser(AtomicInteger()) {
            install(Authentication) {
                jwt(AUTH_JWT) {
                    verifier(JWT.require(algorithm).build())
                    validate { JWTPrincipal(it.payload) }
                }
            }
            install(SSE)
            routing { browserRoutes(bridge, ProgressEvents()) }
        }
        val port = server.engine.resolvedConnectors().single().port
        val base = "http://127.0.0.1:$port"
        settings.update(mapOf(SettingService.BROWSER_CDP to base))
        val client = OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        val url = "https://192.0.2.1/"
        val source = BookSource(bookSourceUrl = url, bookSourceName = "Screen fixture")
        val secondListener = bridge.register(2, null)
        fun launchRequest(context: EngineContext) = async(Dispatchers.IO + context) {
            bridge.getVerificationResult(source, url, "Local fixture", true, null)
        }
        fun request(path: String) = Request.Builder().url("$base$path").header("Authorization", "Bearer $token").build()
        suspend fun verify(keepSse: Boolean) {
            val eventCall = client.newCall(request("/api/events"))
            suspend fun disconnectEvents() {
                eventCall.cancel()
                withTimeout(5_000) {
                    while (bridge.hasListener(1)) {
                        // Probe the closed response through the normal send path without waiting for its heartbeat.
                        bridge.notifyLoginExpired(1, null, "fixture.example.test")
                        delay(50)
                    }
                }
            }
            val firstToken = CompletableDeferred<String>()
            val stream = async(Dispatchers.IO) {
                try {
                    eventCall.execute().use { response ->
                        assertTrue(response.isSuccessful)
                        val body = response.body.source()
                        val data = StringBuilder()
                        var type = ""
                        while (true) {
                            val line = body.readUtf8Line() ?: break
                            when {
                                line.startsWith("event:") -> type = line.substringAfter(':').trim()
                                line.startsWith("data:") -> data.appendLine(line.substringAfter(':').trimStart())
                                line.isEmpty() -> {
                                    if (type == "browser" && !firstToken.isCompleted) {
                                        firstToken.complete(JsonParser.parseString(data.toString()).asJsonObject["token"].asString)
                                    }
                                    data.clear()
                                    type = ""
                                }
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (!eventCall.isCanceled()) throw e
                }
            }
            val firstContext = EngineContext(1)
            val secondContext = EngineContext(2)
            var socket: WebSocket? = null
            try {
                withTimeout(15_000) {
                    while (!bridge.hasListener(1)) delay(10)
                    val first = launchRequest(firstContext)
                    val firstId = firstToken.await()
                    val ready = CompletableDeferred<Unit>()
                    val closed = CompletableDeferred<Unit>()
                    val disconnectRequested = AtomicBoolean()
                    val screen = client.newWebSocket(request("/api/browser/$firstId/screen"), object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (JsonParser.parseString(text).asJsonObject.get("type")?.asString == "ready") ready.complete(Unit)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                            if (disconnectRequested.get() && t is IOException) {
                                closed.complete(Unit)
                            } else {
                                ready.completeExceptionally(t)
                                closed.completeExceptionally(t)
                            }
                        }
                    })
                    socket = screen
                    ready.await()
                    val second = launchRequest(secondContext)
                    var event: JsonObject
                    do {
                        event = JsonParser.parseString(secondListener.receive()).asJsonObject
                    } while (event["type"].asString != "browser")
                    val secondId = event["token"].asString
                    if (!keepSse) {
                        disconnectEvents()
                        assertFalse(first.isCompleted)
                    }
                    disconnectRequested.set(true)
                    if (keepSse) screen.cancel() else assertTrue(screen.close(1000, "done viewing"))
                    closed.await()
                    if (keepSse) {
                        assertNull(withTimeoutOrNull(500) { first.await() })
                        assertNull(bridge.remoteSession(2, secondId))
                        disconnectEvents()
                    }
                    assertEquals(url to "", withTimeout(5_000) { first.await() })
                    bridge.awaitRemote(2, secondId) {}
                    bridge.submit(2, secondId, BrowserBridge.BrowserResult(cancel = true))
                    second.await()
                }
            } finally {
                eventCall.cancel()
                socket?.cancel()
                firstContext.cancelled = true
                secondContext.cancelled = true
                stream.cancel()
            }
        }

        try {
            verify(keepSse = false)
            verify(keepSse = true)
        } finally {
            bridge.unregister(2, secondListener)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            router.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }
}
