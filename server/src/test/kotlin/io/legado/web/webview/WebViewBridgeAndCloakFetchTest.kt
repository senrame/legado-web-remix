package io.legado.web.webview

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.legado.app.data.entities.BookSource
import io.legado.app.help.CacheManager
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.MemoryEngineStore
import io.legado.app.help.engine.SourcePageCookies
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.http.BackstageWebView
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewBridgeAndCloakFetchTest {

    private fun startFakeCdp(
        onCommand: suspend DefaultWebSocketServerSession.(method: String, request: JsonObject) -> Boolean,
    ) = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(WebSockets)
        routing {
            webSocket("/cdp") {
                val contextCounter = AtomicInteger()
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val request = JsonParser.parseString(frame.readText()).asJsonObject
                    val method = request.get("method").asString
                    if (onCommand(method, request)) continue
                    val result = JsonObject().apply {
                        when (method) {
                            "Target.createBrowserContext" -> addProperty("browserContextId", "ctx-${contextCounter.incrementAndGet()}")
                            "Target.createTarget" -> addProperty("targetId", "target-main")
                            "Target.attachToTarget" -> addProperty("sessionId", "session-1")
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
    fun ruleModeBridgeSupportsSourceCacheAsyncRequestsAndEnforcesSecurityGuards() = runBlocking {
        val prevProvider = Engine.webViewProvider
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        NetworkGuard.resetForTests()

        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val upstreamBase = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/api") { ex ->
            ex.use {
                val bytes = "BRIDGE-AJAX-OK".toByteArray()
                it.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        upstream.start()

        val bindingNames = Collections.synchronizedList(mutableListOf<String>())
        val injectedScripts = Collections.synchronizedList(mutableListOf<String>())
        val bridgeResolutions = Collections.synchronizedList(mutableListOf<String>())
        val ajaxResolved = CompletableDeferred<String>()
        val badFnResolved = CompletableDeferred<String>()
        val cryptoResolved = CompletableDeferred<String>()

        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Runtime.addBinding" -> {
                    bindingNames.add(params.get("name").asString)
                    reply(request)
                    true
                }
                "Page.addScriptToEvaluateOnNewDocument" -> {
                    injectedScripts.add(params.get("source").asString)
                    reply(request)
                    true
                }
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    val binding = bindingNames.lastOrNull()
                    val script = injectedScripts.lastOrNull()
                    if (binding != null && script != null) {
                        val secret = Regex("""var SECRET = "([0-9a-f]+)";""").find(script)?.groupValues?.get(1)
                        if (secret != null) {
                            fun emitBinding(obj: JsonObject) = JsonObject().apply {
                                addProperty("name", binding)
                                addProperty("payload", obj.toString())
                            }
                            // 1) Wrong secret must be ignored
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", "wrong-secret")
                                addProperty("op", "source.put")
                                addProperty("key", "rejected")
                                addProperty("value", "bad")
                            }))
                            // 2) Valid source.put and cache.put
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "source.put")
                                addProperty("key", "token")
                                addProperty("value", "abc123")
                            }))
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "cache.put")
                                addProperty("key", "bridge_k")
                                addProperty("value", "bridge_v")
                                addProperty("saveTime", 60)
                            }))
                            // 3) Valid async ajaxAwait
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "java.request")
                                addProperty("id", "req_ajax_1")
                                addProperty("funName", "ajaxAwait")
                                add("params", JsonArray().apply { add("$upstreamBase/api") })
                            }))
                            // 4) Valid async encryptBase64Await
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "java.request")
                                addProperty("id", "req_crypto_1")
                                addProperty("funName", "encryptBase64Await")
                                add("params", JsonArray().apply {
                                    add("AES/ECB/PKCS5Padding")
                                    add("1234567890123456")
                                    add("")
                                    add("hello")
                                })
                            }))
                            // 5) Disallowed function name must fail cleanly
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "java.request")
                                addProperty("id", "req_bad_1")
                                addProperty("funName", "execShell")
                                add("params", JsonArray())
                            }))
                            // Wait briefly before cross-origin navigation test
                            delay(80)
                            emit("Page.frameNavigated", JsonObject().apply {
                                add("frame", JsonObject().apply {
                                    addProperty("id", "target-main")
                                    addProperty("url", "https://evil.example.org/pwn")
                                })
                            })
                            emit("Runtime.bindingCalled", emitBinding(JsonObject().apply {
                                addProperty("secret", secret)
                                addProperty("op", "source.put")
                                addProperty("key", "pwned")
                                addProperty("value", "should-not-write")
                            }))
                        }
                    }
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    if (expr.contains("__legadoBridgeResolve")) {
                        bridgeResolutions.add(expr)
                        if (expr.contains("\"req_ajax_1\"")) ajaxResolved.complete(expr)
                        if (expr.contains("\"req_crypto_1\"")) cryptoResolved.complete(expr)
                        if (expr.contains("\"req_bad_1\"")) badFnResolved.complete(expr)
                        reply(request, JsonObject().apply {
                            add("result", JsonObject().apply { addProperty("type", "undefined") })
                        })
                    } else {
                        val value = if (expr == "location.href") "https://bridge.example.test/page" else "rule-done"
                        reply(request, JsonObject().apply {
                            add("result", JsonObject().apply { addProperty("value", value) })
                        })
                    }
                    true
                }
                "Network.getCookies" -> {
                    reply(request, JsonObject().apply { add("cookies", JsonArray()) })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-rule-bridge-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                provider.timing = CdpWebViewProvider.TimingConfig(
                    baseDelayMs = 150,
                    defaultHtmlExtraDelayMs = 0,
                    evalRetryIntervalsMs = listOf(50),
                )
                Engine.webViewProvider = provider
                val source = BookSource(
                    bookSourceUrl = "https://bridge.example.test",
                    bookSourceName = "BridgeSource",
                )
                val user101 = EngineContext(101L)
                val user202 = EngineContext(202L)
                EngineContext.with(user101) { source.put("init", "v0") }

                val res = withTimeout(5_000) {
                    kotlinx.coroutines.withContext(user101) {
                        BackstageWebView(
                            url = "https://bridge.example.test/page",
                            html = "<html><body>ok</body></html>",
                            javaScript = "window.result",
                            source = source,
                            result = "prev-step",
                            isRule = true,
                        ).getStrResponse()
                    }
                }
                assertEquals("rule-done", res.body)
                assertEquals(1, bindingNames.size)
                assertTrue(injectedScripts.single().contains("\"init\":\"v0\""))
                assertTrue(injectedScripts.single().contains("window.result = \"prev-step\";"))

                val ajaxExpr = withTimeout(3_000) { ajaxResolved.await() }
                assertTrue(ajaxExpr.contains("true, \"BRIDGE-AJAX-OK\""), ajaxExpr)
                val cryptoExpr = withTimeout(3_000) { cryptoResolved.await() }
                assertTrue(cryptoExpr.contains("true, \""), cryptoExpr)
                val badFnExpr = withTimeout(3_000) { badFnResolved.await() }
                assertTrue(badFnExpr.contains("false, "), badFnExpr)

                // Verify user-scoped writes and security rejections
                EngineContext.with(user101) {
                    assertEquals("abc123", source.get("token"))
                    assertEquals("", source.get("rejected"))
                    assertEquals("", source.get("pwned"))
                    assertEquals("bridge_v", CacheManager.get("bridge_k"))
                }
                EngineContext.with(user202) {
                    assertEquals("", source.get("token"))
                    assertNull(CacheManager.get("bridge_k"))
                }

                // Non-rule load must NOT inject any bridge
                val beforeBindings = bindingNames.size
                kotlinx.coroutines.withContext(user101) {
                    BackstageWebView(
                        url = "https://bridge.example.test/normal",
                        html = "<html><body>normal</body></html>",
                        javaScript = "document.title",
                        source = source,
                        isRule = false,
                    ).getStrResponse()
                }
                assertEquals(beforeBindings, bindingNames.size)
            }
        } finally {
            Engine.webViewProvider = prevProvider
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            server.stop(0, 1000)
            upstream.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cloakHttpFallbackHandlesAntiBotStatusPostAndCookiesWithoutAffectingNonCloakSites() = runBlocking {
        val prevProvider = Engine.webViewProvider
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        NetworkGuard.resetForTests()

        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/") { ex ->
            ex.use {
                when (it.requestURI.path) {
                    "/protected-get", "/protected-post" -> {
                        val body = "blocked".toByteArray()
                        it.responseHeaders.set("Content-Type", "text/plain")
                        it.sendResponseHeaders(403, body.size.toLong())
                        it.responseBody.write(body)
                    }
                    else -> {
                        val body = "ok-direct".toByteArray()
                        it.responseHeaders.set("Content-Type", "text/plain")
                        it.sendResponseHeaders(200, body.size.toLong())
                        it.responseBody.write(body)
                    }
                }
            }
        }
        upstream.start()

        val cloakEnabled = AtomicBoolean(false)
        val capturedFetches = Collections.synchronizedList(mutableListOf<WebViewProvider.FetchRequest>())
        val fakeProvider = object : WebViewProvider {
            override suspend fun load(request: WebViewProvider.Request): WebViewProvider.Result =
                WebViewProvider.Result(request.url.orEmpty(), "")

            override fun supportsCloakFetch(url: String?, userId: Long): Boolean = cloakEnabled.get()

            override suspend fun fetchViaCloak(request: WebViewProvider.FetchRequest): WebViewProvider.FetchResult {
                capturedFetches.add(request)
                val targetUrl = request.url.toHttpUrl()
                val bodyText = if (request.method == "POST") {
                    "POST-OK:${String(request.body ?: ByteArray(0), Charsets.UTF_8)}"
                } else {
                    "CLOAK-GET-OK"
                }
                val cookie = Cookie.Builder()
                    .name("cf_clearance")
                    .value("cloak-cookie-1")
                    .hostOnlyDomain(targetUrl.host)
                    .path("/")
                    .build()
                return WebViewProvider.FetchResult(
                    status = 200,
                    url = request.url,
                    body = bodyText.toByteArray(Charsets.UTF_8),
                    contentType = "text/plain; charset=utf-8",
                    responseCookies = listOf(WebViewProvider.ScopedCookies(targetUrl, listOf(cookie))),
                )
            }
        }

        val source = BookSource(
            bookSourceUrl = base,
            bookSourceName = "CloakFallbackSource",
        )
        val user1 = EngineContext(301L)
        val user2 = EngineContext(302L)
        try {
            Engine.webViewProvider = fakeProvider

            // 1) Non-Cloak site: 403 stays 403 and never invokes Cloak fetch
            val nonCloakRes = kotlinx.coroutines.withContext(user1) {
                AnalyzeUrl("$base/protected-get", source = source, coroutineContext = user1).getStrResponseAwait()
            }
            assertEquals(403, nonCloakRes.code())
            assertEquals(0, capturedFetches.size)

            // 2) Cloak-enabled site with followRedirects=false must NOT invoke Cloak fetch
            cloakEnabled.set(true)
            val noRedirectRes = kotlinx.coroutines.withContext(user1) {
                AnalyzeUrl(
                    """$base/protected-get,{"followRedirects":false}""",
                    source = source,
                    coroutineContext = user1,
                ).getStrResponseAwait()
            }
            assertEquals(403, noRedirectRes.code())
            assertEquals(0, capturedFetches.size)

            // 3) Cloak-enabled GET 403 falls back cleanly and persists scoped cookie per user
            val getRes = kotlinx.coroutines.withContext(user1) {
                AnalyzeUrl("$base/protected-get", source = source, coroutineContext = user1).getStrResponseAwait()
            }
            assertEquals(200, getRes.code())
            assertEquals("CLOAK-GET-OK", getRes.body)
            assertEquals(1, capturedFetches.size)
            assertEquals("GET", capturedFetches.last().method)

            val u1Cookies = SourcePageCookies.matching(301L, source.cookieScope(), "$base/protected-get".toHttpUrl())
            val u2Cookies = SourcePageCookies.matching(302L, source.cookieScope(), "$base/protected-get".toHttpUrl())
            assertEquals("cloak-cookie-1", u1Cookies.firstOrNull { it.name == "cf_clearance" }?.value)
            assertTrue(u2Cookies.isEmpty())

            // 4) Cloak-enabled POST JSON 403 forwards method, body, contentType, and previously saved scoped cookie
            val postRes = kotlinx.coroutines.withContext(user1) {
                AnalyzeUrl(
                    """$base/protected-post,{"method":"POST","body":{"q":"test"}}""",
                    source = source,
                    coroutineContext = user1,
                ).getStrResponseAwait()
            }
            assertEquals(200, postRes.code())
            assertTrue(postRes.body.orEmpty().startsWith("POST-OK:"), postRes.body)
            assertEquals("POST", capturedFetches.last().method)
            assertTrue(capturedFetches.last().cookie.orEmpty().contains("cf_clearance=cloak-cookie-1"))
            assertTrue(capturedFetches.last().contentType.orEmpty().contains("application/json"))
        } finally {
            Engine.webViewProvider = prevProvider
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            upstream.stop(0)
        }
    }

    @Test
    fun cdpBrowserFetchExecutesSameOriginFetchDecodesBase64AndCollectsCookies() = runBlocking {
        NetworkGuard.resetForTests()
        val fulfilledBridge = AtomicBoolean(false)
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    val url = params.get("url").asString
                    assertTrue(url.endsWith("/__legado_fetch_bridge__"), url)
                    reply(request)
                    emit("Fetch.requestPaused", JsonObject().apply {
                        addProperty("requestId", "req-bridge")
                        addProperty("resourceType", "Document")
                        addProperty("frameId", "target-main")
                        add("request", JsonObject().apply { addProperty("url", url) })
                    })
                    emit("Page.loadEventFired")
                    true
                }
                "Fetch.fulfillRequest" -> {
                    if (params.get("requestId").asString == "req-bridge") fulfilledBridge.set(true)
                    reply(request)
                    true
                }
                "Runtime.evaluate" -> {
                    val payload = JsonObject().apply {
                        addProperty("status", 200)
                        addProperty("url", "https://cloak.example.test/api/data")
                        addProperty("contentType", "application/json; charset=utf-8")
                        addProperty("bodyBase64", Base64.getEncoder().encodeToString("""{"ok":true}""".toByteArray()))
                    }
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", payload.toString()) })
                    })
                    true
                }
                "Network.getCookies" -> {
                    val arr = JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("name", "sid")
                            addProperty("value", "s999")
                            addProperty("domain", "cloak.example.test")
                            addProperty("path", "/")
                            addProperty("session", true)
                        })
                    }
                    reply(request, JsonObject().apply { add("cookies", arr) })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-fetch-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts")), usingCloak = true).use { provider ->
                val result = withTimeout(5_000) {
                    provider.fetch(
                        WebViewProvider.FetchRequest(
                            url = "https://cloak.example.test/api/data",
                            method = "GET",
                            headerMap = mapOf("Accept" to "application/json", "User-Agent" to "CustomUA/1.0"),
                        )
                    )
                }
                assertTrue(fulfilledBridge.get())
                assertEquals(200, result.status)
                assertEquals("""{"ok":true}""", result.body.toString(Charsets.UTF_8))
                assertEquals("s999", result.responseCookies.flatMap { it.cookies }.firstOrNull { it.name == "sid" }?.value)
            }
        } finally {
            NetworkGuard.resetForTests()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }
}
