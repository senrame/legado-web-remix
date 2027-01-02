package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.MemoryEngineStore
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.http.CookieStore
import io.legado.app.help.source.SourceVerificationHelp
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.security.NetworkGuard
import io.legado.web.service.BrowserBridge
import io.legado.web.service.SettingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloakRemoteBrowserStealthTest {

    private fun startFakeCdp(
        onCommand: suspend DefaultWebSocketServerSession.(method: String, request: JsonObject) -> Boolean,
    ) = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(WebSockets)
        routing {
            get("/json/version") {
                val port = call.request.local.localPort
                call.respondText("""{"webSocketDebuggerUrl":"ws://127.0.0.1:$port/devtools/browser/test"}""")
            }
            webSocket("/devtools/browser/test") {
                val ctxSeq = AtomicInteger()
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val request = JsonParser.parseString(frame.readText()).asJsonObject
                    val method = request.get("method").asString
                    if (onCommand(method, request)) continue
                    val result = JsonObject().apply {
                        when (method) {
                            "Target.createBrowserContext" -> addProperty("browserContextId", "ctx-${ctxSeq.incrementAndGet()}")
                            "Target.createTarget" -> addProperty("targetId", "target-main")
                            "Target.attachToTarget" -> addProperty("sessionId", "session-1")
                            "Network.getCookies" -> add("cookies", JsonArray())
                            "Runtime.evaluate" -> add("result", JsonObject().apply { addProperty("value", "ok") })
                        }
                    }
                    send(Frame.Text(JsonObject().apply {
                        add("id", request.get("id"))
                        add("result", result)
                    }.toString()))
                }
            }
        }
    }.start(false)

    private suspend fun DefaultWebSocketServerSession.reply(request: JsonObject, result: JsonObject = JsonObject()) {
        send(Frame.Text(JsonObject().apply {
            add("id", request.get("id"))
            add("result", result)
        }.toString()))
    }

    private suspend fun DefaultWebSocketServerSession.emit(method: String, params: JsonObject = JsonObject()) {
        send(Frame.Text(JsonObject().apply {
            addProperty("sessionId", "session-1")
            addProperty("method", method)
            add("params", params)
        }.toString()))
    }

    @Test
    fun cloakRemoteSessionAvoidsMobileEmulationScriptInjectionHeaderLeaksAndAutoReload() = runBlocking {
        val commands = Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            commands.add(method to params)
            when (method) {
                "Browser.getWindowForTarget" -> {
                    reply(request, JsonObject().apply {
                        addProperty("windowId", 7)
                        add("bounds", JsonObject().apply {
                            addProperty("width", 800)
                            addProperty("height", 600)
                            addProperty("windowState", "normal")
                        })
                    })
                    true
                }
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cloak-remote-stealth-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val manager = RemoteBrowserManager(
            cdp = { "http://127.0.0.1:$port" },
            contexts = BrowserContexts(dir.resolve("contexts")),
            usingCloak = true,
        )
        try {
            withTimeout(8_000) {
                val session = manager.open(
                    RemoteBrowserManager.OpenRequest(
                        method = "GET",
                        url = "https://protected.example/check",
                        headers = mapOf(
                            "User-Agent" to "CustomMobile/1.0",
                            "Referer" to "https://protected.example/list",
                            "Origin" to "https://protected.example",
                            "Accept" to "application/json",
                            "Accept-Language" to "zh-CN",
                            "Sec-Ch-Ua" to "\"Spoof\";v=\"1\"",
                            "Sec-Fetch-Site" to "same-origin",
                            "X-Requested-With" to "XMLHttpRequest",
                            "X-Custom" to "value",
                        ),
                    )
                )
                assertTrue(session.desktop, "Cloak remote session must start in desktop mode")
                session.input(RemoteSession.Input(type = "resize", width = 412, height = 740))
                delay(150)

                val methods = commands.map { it.first }
                assertFalse("Emulation.setDeviceMetricsOverride" in methods, "Cloak must not set DevTools viewport override on start or resize")
                assertFalse("Emulation.setTouchEmulationEnabled" in methods, "Cloak must not enable touch emulation on start")
                assertFalse("Page.addScriptToEvaluateOnNewDocument" in methods, "Cloak must not inject main-world/iframe scripts")
                assertFalse("Network.setExtraHTTPHeaders" in methods, "Cloak must not apply global extra HTTP headers")
                assertFalse("Runtime.evaluate" in methods, "Cloak must not run detectDesktop Runtime.evaluate during load")
                assertFalse("Page.reload" in methods, "Cloak must not auto-reload during challenge load")

                val setBounds = commands.filter { it.first == "Browser.setWindowBounds" }.map { it.second }
                assertEquals(1, setBounds.size)
                assertEquals(7, setBounds[0].get("windowId")?.asInt)
                assertEquals(1280, setBounds[0].getAsJsonObject("bounds")?.get("width")?.asInt)
                assertEquals(800, setBounds[0].getAsJsonObject("bounds")?.get("height")?.asInt)
                val nav = commands.first { it.first == "Page.navigate" }.second
                assertEquals("https://protected.example/list", nav.get("referrer")?.asString)

                // Cloak refuses mobile viewport emulation to protect desktop browser fingerprint consistency.
                session.input(RemoteSession.Input(type = "viewMode", action = "mobile"))
                assertTrue(session.desktop, "Cloak remote session must stay locked to desktop mode")
                assertFalse(commands.any { it.first == "Emulation.setDeviceMetricsOverride" })
                assertFalse(commands.any { it.first == "Emulation.setTouchEmulationEnabled" })
                assertFalse(commands.any { it.first == "Page.reload" })

                session.close()
            }
        } finally {
            manager.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun standardRemoteSessionKeepsMobileModeAndStripsBrowserManagedHeaders() = runBlocking {
        val commands = Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            commands.add(method to params)
            false
        }
        val dir = Files.createTempDirectory("std-remote-headers-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val manager = RemoteBrowserManager(
            cdp = { "http://127.0.0.1:$port" },
            contexts = BrowserContexts(dir.resolve("contexts")),
            usingCloak = false,
        )
        try {
            withTimeout(8_000) {
                val session = manager.open(
                    RemoteBrowserManager.OpenRequest(
                        method = "GET",
                        url = "https://normal.example/login",
                        headers = mapOf(
                            "User-Agent" to "Custom/1.0",
                            "Origin" to "https://normal.example",
                            "Accept" to "*/*",
                            "Accept-Language" to "zh-CN",
                            "Sec-Ch-Ua-Mobile" to "?1",
                            "Sec-Fetch-Mode" to "cors",
                            "X-Requested-With" to "XMLHttpRequest",
                            "Upgrade-Insecure-Requests" to "1",
                            "Proxy-Authorization" to "Basic secret",
                            "X-App-Header" to "allowed",
                        ),
                    )
                )
                assertFalse(session.desktop, "Non-Cloak remote session preserves mobile-first default")
                assertTrue(commands.any { it.first == "Emulation.setDeviceMetricsOverride" && it.second.get("mobile")?.asBoolean == true })
                assertTrue(commands.any { it.first == "Page.addScriptToEvaluateOnNewDocument" })
                val extra = commands.first { it.first == "Network.setExtraHTTPHeaders" }.second.getAsJsonObject("headers")
                assertEquals(setOf("X-App-Header"), extra.keySet())
                assertEquals("allowed", extra.get("X-App-Header").asString)
                session.close()
            }
        } finally {
            manager.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cloakAutoChallengeWaitsPastInitial403UntilSolved() = runBlocking {
        val evalPolls = AtomicInteger(0)
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    // Cloudflare challenge pages initially respond with HTTP 403 before auto-solving and redirecting.
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", 403)
                            addProperty("url", "https://protected.example/book/1")
                        })
                    })
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression")?.asString.orEmpty()
                    val value = when {
                        expr.contains("_cf_chl_opt") -> if (evalPolls.incrementAndGet() >= 2) "false" else "true"
                        expr == "location.href" -> "https://protected.example/book/1"
                        expr == "navigator.userAgent" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakUA/145"
                        else -> "ok"
                    }
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", value) })
                    })
                    true
                }
                "Network.getCookies" -> {
                    reply(request, JsonObject().apply {
                        add("cookies", JsonArray().apply {
                            add(JsonObject().apply {
                                addProperty("name", "cf_clearance")
                                addProperty("value", "solved-token")
                                addProperty("domain", ".protected.example")
                                addProperty("path", "/")
                                addProperty("secure", true)
                            })
                        })
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cloak-challenge-403-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val provider = CdpWebViewProvider(
            cdp = { "http://127.0.0.1:$port" },
            contexts = BrowserContexts(dir.resolve("contexts")),
            usingCloak = true,
        )
        try {
            withTimeout(15_000) {
                val res = provider.load(
                    WebViewProvider.Request(
                        url = "https://protected.example/book/1",
                        html = null,
                        javaScript = null,
                        headerMap = null,
                        challenge = true,
                    )
                )
                assertEquals("https://protected.example/book/1", res.url)
                assertEquals("cf_clearance=solved-token", res.cookies)
                assertEquals("Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakUA/145", res.userAgent)

                // Non-challenge requests on Cloak still surface HTTP 403 as BrowserChallengeException.
                assertFailsWith<BrowserChallengeException> {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://protected.example/book/1",
                            html = null,
                            javaScript = null,
                            headerMap = null,
                            challenge = false,
                        )
                    )
                }
            }
        } finally {
            provider.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun remoteChallengeCompletionSavesBrowserUserAgentScopedPerAccount() = runBlocking {
        val includeClearance = java.util.concurrent.atomic.AtomicBoolean(true)
        val emit403 = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            when (method) {
                "Page.navigate" -> {
                    val navUrl = params.get("url")?.asString.orEmpty()
                    reply(request)
                    if (emit403.get()) {
                        emit("Network.responseReceived", JsonObject().apply {
                            addProperty("frameId", "target-main")
                            addProperty("type", "Document")
                            add("response", JsonObject().apply {
                                addProperty("status", 403)
                                addProperty("url", navUrl)
                            })
                        })
                    }
                    // Simulate passing challenge and reloading to 200 before user clicks Finish.
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", 200)
                            addProperty("url", navUrl)
                        })
                    })
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression")?.asString.orEmpty()
                    val value = when {
                        expr == "location.href" -> if (includeClearance.get()) "https://cf-site.example/page" else "https://plain-login.example/page"
                        expr == "navigator.userAgent" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakWin/145"
                        else -> "<html>ok</html>"
                    }
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", value) })
                    })
                    true
                }
                "Network.getCookies" -> {
                    val list = JsonArray()
                    if (includeClearance.get()) {
                        list.add(JsonObject().apply {
                            addProperty("name", "cf_clearance")
                            addProperty("value", "abc123")
                            addProperty("domain", ".cf-site.example")
                            addProperty("secure", true)
                        })
                    } else {
                        list.add(JsonObject().apply {
                            addProperty("name", "sid")
                            addProperty("value", "plain")
                            addProperty("domain", "plain-login.example")
                            addProperty("secure", true)
                        })
                    }
                    reply(request, JsonObject().apply { add("cookies", list) })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("remote-challenge-ua-").toFile()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:$dir/test.db", "", "", 1))
        val settings = SettingService()
        val port = server.engine.resolvedConnectors().single().port
        settings.update(
            mapOf(
                SettingService.BROWSER_CDP to "http://127.0.0.1:$port",
                SettingService.CLOAK_BROWSER_CDP to "http://127.0.0.1:$port",
                SettingService.CLOAK_BROWSER_SITES to "cf-site.example",
            )
        )
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        val router = BrowserRouter(settings, BrowserContexts(dir.resolve("contexts")))
        val bridge = BrowserBridge().apply { browserRouter = router; remoteEnabled = { true } }
        val events = bridge.register(1L, null)
        try {
            withTimeout(15_000) {
                suspend fun nextBrowserToken(): String {
                    while (true) {
                        val ev = JsonParser.parseString(events.receive()).asJsonObject
                        if (ev.get("type")?.asString == "browser") return ev.get("token").asString
                    }
                }
                val cfSource = BookSource(bookSourceUrl = "https://cf-site.example", bookSourceName = "CF")
                val job1 = async(Dispatchers.IO) {
                    EngineContext.with(EngineContext(1L)) {
                        bridge.getVerificationResult(cfSource, "https://cf-site.example/page", "验证", true, null)
                    }
                }
                val token1 = nextBrowserToken()
                bridge.awaitRemote(1L, token1) {}
                bridge.submit(1L, token1, BrowserBridge.BrowserResult())
                job1.await()

                EngineContext.with(EngineContext(1L)) {
                    assertEquals(
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakWin/145",
                        ChallengeSolver.userAgentFor("https://cf-site.example/page"),
                    )
                }
                EngineContext.with(EngineContext(2L)) {
                    assertNull(ChallengeSolver.userAgentFor("https://cf-site.example/page"))
                }

                // Normal non-challenge login page must not overwrite ChallengeSolver UA.
                includeClearance.set(false)
                emit403.set(false)
                val plainSource = BookSource(bookSourceUrl = "https://plain-login.example", bookSourceName = "Plain")
                val job2 = async(Dispatchers.IO) {
                    EngineContext.with(EngineContext(1L)) {
                        bridge.getVerificationResult(plainSource, "https://plain-login.example/page", "登录", true, null)
                    }
                }
                val token2 = nextBrowserToken()
                bridge.awaitRemote(1L, token2) {}
                bridge.submit(1L, token2, BrowserBridge.BrowserResult())
                job2.await()

                EngineContext.with(EngineContext(1L)) {
                    assertNull(ChallengeSolver.userAgentFor("https://plain-login.example/page"))
                }
            }
        } finally {
            Engine.store = prevStore
            bridge.unregister(1L, events)
            router.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cloakWebViewWaitsForCfMitigated403AndDefaultBrowserFlagsCfMitigated503() = runBlocking {
        val evalPolls = AtomicInteger(0)
        var statusToEmit = 403
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", statusToEmit)
                            addProperty("url", "https://cf-webview.example/chapter/1")
                            add("headers", JsonObject().apply {
                                addProperty("Cf-Mitigated", "challenge")
                            })
                        })
                    })
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression")?.asString.orEmpty()
                    val value = when {
                        expr.contains("_cf_chl_opt") -> if (evalPolls.incrementAndGet() >= 2) "false" else "true"
                        expr == "location.href" -> "https://cf-webview.example/chapter/1"
                        expr == "navigator.userAgent" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakWV/145"
                        expr == "document.title" -> "Real Chapter Title"
                        else -> "ok"
                    }
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", value) })
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cloak-webview-cf-header-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        try {
            withTimeout(15_000) {
                // 1. Cloak webView (challenge=false) encountering 403 + cf-mitigated: challenge waits for clearance then runs JS.
                CdpWebViewProvider({ "http://127.0.0.1:$port" }, BrowserContexts(dir.resolve("ctx-cloak")), usingCloak = true).use { cloak ->
                    cloak.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 10L)
                    val res = kotlinx.coroutines.withContext(EngineContext(1L)) {
                        cloak.load(
                            WebViewProvider.Request(
                                url = "https://cf-webview.example/chapter/1",
                                html = null,
                                javaScript = "document.title",
                                headerMap = null,
                                challenge = false,
                            )
                        )
                    }
                    assertEquals("Real Chapter Title", res.body)
                    EngineContext.with(EngineContext(1L)) {
                        assertEquals(
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakWV/145",
                            ChallengeSolver.userAgentFor("https://cf-webview.example/chapter/1"),
                        )
                    }
                }

                // 2. Default browser encountering 503 + cf-mitigated: challenge raises BrowserChallengeException to offer switching to Cloak.
                statusToEmit = 503
                CdpWebViewProvider({ "http://127.0.0.1:$port" }, BrowserContexts(dir.resolve("ctx-default")), usingCloak = false).use { standard ->
                    val err = assertFailsWith<BrowserChallengeException> {
                        standard.load(
                            WebViewProvider.Request(
                                url = "https://cf-webview.example/chapter/1",
                                html = null,
                                javaScript = "document.title",
                                headerMap = null,
                                challenge = false,
                            )
                        )
                    }
                    assertEquals(503, err.status)
                }
            }
        } finally {
            Engine.store = prevStore
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun remoteSwitchCloakTriggersOnCfMitigated503AndRemembersEntryAndRedirectHosts() = runBlocking {
        val server = startFakeCdp { method, request ->
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.frameNavigated", JsonObject().apply {
                        add("frame", JsonObject().apply {
                            addProperty("id", "target-main")
                            addProperty("url", "https://verify.redirect.example/challenge")
                        })
                    })
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", 503)
                            addProperty("url", "https://verify.redirect.example/challenge")
                            add("headers", JsonObject().apply {
                                addProperty("cf-mitigated", "challenge")
                            })
                        })
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("remote-switch-cloak-").toFile()
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:$dir/test.db", "", "", 1))
        val settings = SettingService()
        val port = server.engine.resolvedConnectors().single().port
        settings.update(
            mapOf(
                SettingService.BROWSER_CDP to "http://127.0.0.1:$port",
                SettingService.CLOAK_BROWSER_CDP to "http://127.0.0.1:$port",
            )
        )
        val router = BrowserRouter(settings, BrowserContexts(dir.resolve("contexts")))
        val bridge = BrowserBridge().apply { browserRouter = router; remoteEnabled = { true } }
        val events = bridge.register(5L, null)
        val user = io.legado.web.auth.UserPrincipal(5L, "reader", "user")
        try {
            withTimeout(15_000) {
                val source = BookSource(bookSourceUrl = "https://entry.redirect.example", bookSourceName = "Redirect")
                val job = async(Dispatchers.IO) {
                    EngineContext.with(EngineContext(5L)) {
                        bridge.getVerificationResult(source, "https://entry.redirect.example/book", "验证", true, null)
                    }
                }
                val firstToken = JsonParser.parseString(events.receive()).asJsonObject.get("token").asString
                val session = bridge.awaitRemote(5L, firstToken) {}
                // Wait briefly for the 503 cf-mitigated event to be processed.
                val deadline = System.currentTimeMillis() + 3_000
                while ((!session.challenge || session.currentUrl != "https://verify.redirect.example/challenge") && System.currentTimeMillis() < deadline) {
                    delay(20)
                }
                assertTrue(session.challenge, "503 + cf-mitigated: challenge must activate Cloak switch banner")
                assertTrue(session.everChallenged)
                bridge.switchCloak(user, firstToken)

                // Cancel the retried Cloak remote browser session cleanly.
                var secondToken: String
                while (true) {
                    val ev = JsonParser.parseString(events.receive()).asJsonObject
                    if (ev.get("type")?.asString == "browser") {
                        secondToken = ev.get("token").asString
                        break
                    }
                }
                bridge.submit(5L, secondToken, BrowserBridge.BrowserResult(cancel = true))
                job.await()

                assertTrue(router.destination("https://verify.redirect.example/challenge", 5L).cloak)
                assertTrue(router.destination("https://entry.redirect.example/book", 5L).cloak)
            }
        } finally {
            bridge.unregister(5L, events)
            router.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cloakSnifferSkipsChallengePageScriptAndUrlsUntilReal200Loads() = runBlocking {
        val jsEvaluatedDuringChallenge = java.util.concurrent.atomic.AtomicBoolean(false)
        val challengeCleared = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    // Step 1: Cloudflare 403 challenge page loads and makes challenge requests.
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", 403)
                            addProperty("url", "https://media-cf.example/watch/1")
                            add("headers", JsonObject().apply { addProperty("cf-mitigated", "challenge") })
                        })
                    })
                    emit("Page.loadEventFired")
                    emit("Network.requestWillBeSent", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Script")
                        add("request", JsonObject().apply {
                            addProperty("url", "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/turnstile.js")
                        })
                    })
                    // Give sniffer JS window a chance to misfire if challenge guard were missing.
                    delay(120)
                    // Step 2: Challenge passes and real 200 page loads.
                    challengeCleared.set(true)
                    emit("Network.responseReceived", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("type", "Document")
                        add("response", JsonObject().apply {
                            addProperty("status", 200)
                            addProperty("url", "https://media-cf.example/watch/1")
                            add("headers", JsonObject())
                        })
                    })
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression")?.asString.orEmpty()
                    if (expr == "triggerPlay()") {
                        if (!challengeCleared.get()) jsEvaluatedDuringChallenge.set(true)
                        reply(request, JsonObject().apply { add("result", JsonObject().apply { addProperty("value", "ok") }) })
                        emit("Network.requestWillBeSent", JsonObject().apply {
                            addProperty("frameId", "target-main")
                            addProperty("type", "XHR")
                            add("request", JsonObject().apply {
                                addProperty("url", "https://cdn.media-cf.example/live/playlist.m3u8")
                            })
                        })
                    } else {
                        val value = if (expr == "navigator.userAgent") "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakSniff/145" else "ok"
                        reply(request, JsonObject().apply { add("result", JsonObject().apply { addProperty("value", value) }) })
                    }
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cloak-sniffer-cf-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        try {
            withTimeout(10_000) {
                CdpWebViewProvider({ "http://127.0.0.1:$port" }, BrowserContexts(dir.resolve("ctx")), usingCloak = true).use { cloak ->
                    cloak.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 20L)
                    val res = kotlinx.coroutines.withContext(EngineContext(1L)) {
                        cloak.load(
                            WebViewProvider.Request(
                                url = "https://media-cf.example/watch/1",
                                html = null,
                                javaScript = "triggerPlay()",
                                headerMap = null,
                                sourceRegex = "https://.*",
                            )
                        )
                    }
                    assertFalse(jsEvaluatedDuringChallenge.get(), "Sniffer JS must not run on Cloudflare challenge page")
                    assertEquals("https://cdn.media-cf.example/live/playlist.m3u8", res.body)
                    EngineContext.with(EngineContext(1L)) {
                        assertEquals(
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CloakSniff/145",
                            ChallengeSolver.userAgentFor("https://media-cf.example/watch/1"),
                        )
                    }
                }
            }
        } finally {
            Engine.store = prevStore
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cloakRestoresMaximizedWindowBeforeApplyingComfortableDesktopBounds() = runBlocking {
        val commands = Collections.synchronizedList(mutableListOf<Pair<String, JsonObject>>())
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params") ?: JsonObject()
            commands.add(method to params)
            if (method == "Browser.getWindowForTarget") {
                reply(request, JsonObject().apply {
                    addProperty("windowId", 11)
                    add("bounds", JsonObject().apply {
                        addProperty("width", 1920)
                        addProperty("height", 1080)
                        addProperty("windowState", "maximized")
                    })
                })
                true
            } else {
                false
            }
        }
        val dir = Files.createTempDirectory("cloak-remote-bounds-").toFile()
        val port = server.engine.resolvedConnectors().single().port
        val manager = RemoteBrowserManager(
            cdp = { "http://127.0.0.1:$port" },
            contexts = BrowserContexts(dir.resolve("contexts")),
            usingCloak = true,
        )
        try {
            withTimeout(8_000) {
                val session = manager.open(
                    RemoteBrowserManager.OpenRequest(
                        method = "GET",
                        url = "https://protected.example/",
                    )
                )
                val setBounds = commands.filter { it.first == "Browser.setWindowBounds" }.map { it.second }
                assertEquals(2, setBounds.size)
                assertEquals("normal", setBounds[0].getAsJsonObject("bounds")?.get("windowState")?.asString)
                assertEquals(1280, setBounds[1].getAsJsonObject("bounds")?.get("width")?.asInt)
                assertEquals(800, setBounds[1].getAsJsonObject("bounds")?.get("height")?.asInt)
                session.close()
            }
        } finally {
            manager.close()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun postChallengeOpensCleanGetHomepageBeforeReplayingOriginalPost() = runBlocking {
        val postBodies = Collections.synchronizedList(mutableListOf<String>())
        val verifyUrls = Collections.synchronizedList(mutableListOf<String>())
        val site = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post("/search/") {
                    val body = call.receiveText()
                    postBodies.add(body)
                    val cookie = call.request.headers["Cookie"].orEmpty()
                    if (!cookie.contains("cf_clearance=verified_ok")) {
                        call.response.header("cf-mitigated", "challenge")
                        call.respondText(
                            "<title>Just a moment...</title>",
                            status = HttpStatusCode.Forbidden,
                        )
                    } else {
                        call.respondText("ok:$body")
                    }
                }
            }
        }.start(false)
        val port = site.engine.resolvedConnectors().single().port
        val prevStore = Engine.store
        val prevProvider = Engine.webViewProvider
        val prevHandler = SourceVerificationHelp.handler
        NetworkGuard.configure { "127.0.0.1" }
        Engine.store = MemoryEngineStore()
        Engine.webViewProvider = null
        try {
            assertEquals(
                "https://search.example/",
                AnalyzeUrl("""https://search.example/search/,{"method":"POST","body":"q=test"}""").challengeEntryUrl(),
            )
            assertEquals(
                "https://search.example:8443/",
                AnalyzeUrl("""https://search.example:8443/api/search,{"method":"POST","body":"q=test"}""").challengeEntryUrl(),
            )
            assertEquals(
                "https://search.example/book/123?page=2",
                AnalyzeUrl("https://search.example/book/123?page=2").challengeEntryUrl(),
            )

            val source = BookSource(
                bookSourceUrl = "http://127.0.0.1:$port",
                bookSourceName = "PostChallengeTest",
            )
            SourceVerificationHelp.handler = object : SourceVerificationHelp.Handler {
                override fun getVerificationResult(
                    source: io.legado.app.data.entities.BaseSource,
                    url: String,
                    title: String,
                    useBrowser: Boolean,
                    html: String?,
                ): Pair<String, String> {
                    verifyUrls.add(url)
                    CookieStore.replaceCookie(url, "cf_clearance=verified_ok")
                    return url to "<html>home</html>"
                }
            }

            val res = kotlinx.coroutines.withContext(EngineContext(42L)) {
                AnalyzeUrl(
                    mUrl = """http://127.0.0.1:$port/search/,{"method":"POST","body":"searchkey=alpha"}""",
                    source = source,
                ).getStrResponseAwait(useWebView = false, skipRateLimit = true)
            }
            assertEquals(listOf("http://127.0.0.1:$port/"), verifyUrls)
            assertEquals(200, res.code())
            assertEquals("ok:searchkey=alpha", res.body)
            assertEquals(listOf("searchkey=alpha", "searchkey=alpha"), postBodies)
        } finally {
            SourceVerificationHelp.handler = prevHandler
            Engine.webViewProvider = prevProvider
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            site.stop(0, 1000)
        }
    }

    @Test
    fun postChallengeFallsBackToExactPathIfAutoHomeSolveDidNotClearPathChallenge() = runBlocking {
        val autoUrls = Collections.synchronizedList(mutableListOf<String>())
        val manualUrls = Collections.synchronizedList(mutableListOf<String>())
        val site = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post("/search/") {
                    val body = call.receiveText()
                    val cookie = call.request.headers["Cookie"].orEmpty()
                    if (!cookie.contains("cf_clearance=path_ok")) {
                        call.response.header("cf-mitigated", "challenge")
                        call.respondText("<title>Just a moment...</title>", status = HttpStatusCode.Forbidden)
                    } else {
                        call.respondText("path-ok:$body")
                    }
                }
            }
        }.start(false)
        val port = site.engine.resolvedConnectors().single().port
        val prevStore = Engine.store
        val prevProvider = Engine.webViewProvider
        val prevHandler = SourceVerificationHelp.handler
        NetworkGuard.configure { "127.0.0.1" }
        Engine.store = MemoryEngineStore()
        Engine.webViewProvider = object : WebViewProvider {
            override suspend fun load(request: WebViewProvider.Request): WebViewProvider.Result {
                autoUrls.add(request.url.orEmpty())
                // Simulate homepage returning 200 without earning a path-specific cf_clearance.
                return WebViewProvider.Result(request.url.orEmpty(), "<html>home</html>", "session=1", "TestBrowser/1.0")
            }
        }
        SourceVerificationHelp.handler = object : SourceVerificationHelp.Handler {
            override fun getVerificationResult(
                source: io.legado.app.data.entities.BaseSource,
                url: String,
                title: String,
                useBrowser: Boolean,
                html: String?,
            ): Pair<String, String> {
                manualUrls.add(url)
                CookieStore.replaceCookie(url, "cf_clearance=path_ok")
                return url to "<html>verified</html>"
            }
        }
        try {
            val source = BookSource(
                bookSourceUrl = "http://127.0.0.1:$port",
                bookSourceName = "PathScopedChallengeTest",
            )
            val res = kotlinx.coroutines.withContext(EngineContext(43L)) {
                AnalyzeUrl(
                    mUrl = """http://127.0.0.1:$port/search/,{"method":"POST","body":"searchkey=beta"}""",
                    source = source,
                ).getStrResponseAwait(useWebView = false, skipRateLimit = true)
            }
            assertEquals(listOf("http://127.0.0.1:$port/"), autoUrls)
            assertEquals(listOf("http://127.0.0.1:$port/search/"), manualUrls)
            assertEquals(200, res.code())
            assertEquals("path-ok:searchkey=beta", res.body)
        } finally {
            SourceVerificationHelp.handler = prevHandler
            Engine.webViewProvider = prevProvider
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            site.stop(0, 1000)
        }
    }
}
