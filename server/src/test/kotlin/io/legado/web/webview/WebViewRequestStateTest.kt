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
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.MemoryEngineStore
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.engine.sourceScriptCookies
import io.legado.app.help.http.BackstageWebView
import io.legado.app.help.http.CookieStore
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewRequestStateTest {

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
    fun webViewFiltersInternalHeadersPassesRefererAndAppliesCustomUaOnlyWhenSafe() = runBlocking {
        val extraHeaders = Collections.synchronizedList(mutableListOf<JsonObject>())
        val uaOverrides = Collections.synchronizedList(mutableListOf<String>())
        val navigateParams = Collections.synchronizedList(mutableListOf<JsonObject>())
        val setCookiesCalls = Collections.synchronizedList(mutableListOf<JsonArray>())
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Network.setExtraHTTPHeaders" -> {
                    extraHeaders.add(params.getAsJsonObject("headers"))
                    reply(request)
                    true
                }
                "Network.setUserAgentOverride" -> {
                    uaOverrides.add(params.get("userAgent").asString)
                    reply(request)
                    true
                }
                "Network.setCookies" -> {
                    setCookiesCalls.add(params.getAsJsonArray("cookies"))
                    reply(request)
                    true
                }
                "Page.navigate" -> {
                    navigateParams.add(params)
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    val value = when (expr) {
                        "location.href" -> "https://example.test/page"
                        "navigator.userAgent" -> "HeadlessChrome/159"
                        else -> "false"
                    }
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", value) })
                    })
                    true
                }
                "Network.getCookies" -> {
                    reply(request, JsonObject().apply { add("cookies", JsonArray()) })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-headers-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        val prevStore = Engine.store
        Engine.store = MemoryEngineStore()
        try {
            val requestHeaders = linkedMapOf(
                "User-Agent" to "CustomMobile/1.0",
                "Referer" to "https://ref.example.test/list",
                "Cookie" to "explicit=1",
                "CookieJar" to "1",
                "proxy" to "http://proxy.invalid:8080",
                "Proxy-Authorization" to "Basic secret",
                "Host" to "spoof.invalid",
                "Content-Length" to "999",
                "Accept-Encoding" to "gzip",
                "Connection" to "keep-alive",
                "Origin" to "https://spoof.invalid",
                "Sec-Ch-Ua" to "\"Spoof\";v=\"1\"",
                "Sec-Fetch-Site" to "cross-site",
                "Upgrade-Insecure-Requests" to "1",
                "X-Custom" to "kept",
            )
            // 1. Normal headless Chromium applies custom UA, forwards Referer to Page.navigate, strips internal headers, preserves explicit Cookie.
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts-normal"))).use { provider ->
                provider.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 10L)
                withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/page",
                            html = null,
                            javaScript = "document.title",
                            headerMap = requestHeaders,
                            cookie = "",
                        )
                    )
                }
                assertEquals(listOf("CustomMobile/1.0"), uaOverrides)
                assertEquals(1, extraHeaders.size)
                assertEquals(setOf("X-Custom"), extraHeaders[0].keySet())
                assertEquals("kept", extraHeaders[0].get("X-Custom").asString)
                assertEquals("https://ref.example.test/list", navigateParams.last().get("referrer").asString)
                assertEquals(1, setCookiesCalls.size)
                assertEquals("explicit", setCookiesCalls[0][0].asJsonObject.get("name").asString)
                assertEquals("1", setCookiesCalls[0][0].asJsonObject.get("value").asString)

                // 2. Domain with saved ChallengeSolver UA keeps native browser UA instead of custom UA.
                uaOverrides.clear()
                EngineContext.with(EngineContext(1L)) {
                    ChallengeSolver.saveUserAgent("https://example.test/page", "SolvedBrowser/159")
                    runBlocking {
                        withTimeout(5_000) {
                            provider.load(
                                WebViewProvider.Request(
                                    url = "https://example.test/page",
                                    html = null,
                                    javaScript = "document.title",
                                    headerMap = mapOf("User-Agent" to "CustomMobile/1.0"),
                                )
                            )
                        }
                    }
                }
                assertTrue(uaOverrides.isEmpty(), "Solved challenge domain must keep native browser UA")

                // 3. Explicit "User-Agent: null" does not override browser UA.
                withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://other.example.test/page",
                            html = null,
                            javaScript = "document.title",
                            headerMap = mapOf("User-Agent" to "null"),
                        )
                    )
                }
                assertTrue(uaOverrides.isEmpty())
            }

            // 4. Cloak browser never overrides its native stealth UA and strips browser-managed headers like Accept/Accept-Language/X-Requested-With.
            extraHeaders.clear()
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts-cloak")), usingCloak = true).use { cloak ->
                cloak.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 10L)
                withTimeout(5_000) {
                    cloak.load(
                        WebViewProvider.Request(
                            url = "https://other.example.test/page",
                            html = null,
                            javaScript = "document.title",
                            headerMap = mapOf(
                                "User-Agent" to "CustomMobile/1.0",
                                "Accept" to "application/json",
                                "Accept-Language" to "zh-CN",
                                "X-Requested-With" to "XMLHttpRequest",
                                "DNT" to "1",
                                "Sec-Ch-Ua-Mobile" to "?1",
                                "X-Custom" to "cloak-kept",
                            ),
                        )
                    )
                }
                assertTrue(uaOverrides.isEmpty(), "Cloak browser must never override native UA")
                assertEquals(1, extraHeaders.size)
                assertEquals(setOf("X-Custom"), extraHeaders[0].keySet())
                assertEquals("cloak-kept", extraHeaders[0].get("X-Custom").asString)
            }
        } finally {
            Engine.store = prevStore
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun webViewPersistsNewCookiesScopedByAccountSourceAndHostForSubsequentHttpAndWebView() = runBlocking {
        val lastHttpCookie = AtomicReference<String?>()
        val httpUpstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val httpPort = httpUpstream.address.port
        val pageBase = "http://127.0.0.1:$httpPort"
        val otherHostBase = "http://localhost:$httpPort"
        httpUpstream.createContext("/") { exchange ->
            exchange.use {
                lastHttpCookie.set(it.requestHeaders.getFirst("Cookie"))
                val body = "ok".toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        httpUpstream.start()

        val seededCookiesPerLoad = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val cdpServer = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Network.setCookies" -> {
                    val map = params.getAsJsonArray("cookies").associate { el ->
                        val o = el.asJsonObject
                        o.get("name").asString to o.get("value").asString
                    }
                    seededCookiesPerLoad.add(map)
                    reply(request)
                    true
                }
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    val value = if (expr == "location.href") "$pageBase/watch/1" else "page-ok"
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", value) })
                    })
                    true
                }
                "Network.getCookies" -> {
                    val cookies = JsonArray().apply {
                        // Unchanged legacy cookie: must not be copied into SourcePageCookies.
                        add(JsonObject().apply {
                            addProperty("name", "legacy")
                            addProperty("value", "old")
                            addProperty("domain", "127.0.0.1")
                            addProperty("path", "/")
                            addProperty("session", true)
                        })
                        // Newly set HttpOnly stream cookie from WebView.
                        add(JsonObject().apply {
                            addProperty("name", "stream_sid")
                            addProperty("value", "secret-user1")
                            addProperty("domain", "127.0.0.1")
                            addProperty("path", "/")
                            addProperty("httpOnly", true)
                            addProperty("session", true)
                        })
                        // Newly set JS-visible cookie from WebView.
                        add(JsonObject().apply {
                            addProperty("name", "js_flag")
                            addProperty("value", "enabled")
                            addProperty("domain", "127.0.0.1")
                            addProperty("path", "/")
                            addProperty("httpOnly", false)
                            addProperty("session", true)
                        })
                    }
                    reply(request, JsonObject().apply { add("cookies", cookies) })
                    true
                }
                else -> false
            }
        }

        val dir = Files.createTempDirectory("cdp-cookie-handoff-").toFile()
        val endpoint = "ws://127.0.0.1:${cdpServer.engine.resolvedConnectors().single().port}/cdp"
        val prevStore = Engine.store
        val prevProvider = Engine.webViewProvider
        Engine.store = MemoryEngineStore()
        NetworkGuard.resetForTests()
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                provider.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 10L)
                Engine.webViewProvider = provider

                val sourceA = BookSource(bookSourceUrl = pageBase, bookSourceName = "Source A").apply { runtimeId = 101L }
                val sourceB = BookSource(bookSourceUrl = pageBase, bookSourceName = "Source B").apply { runtimeId = 102L }

                // Seed legacy cookie for user 1 only.
                EngineContext.with(EngineContext(1L)) {
                    CookieStore.setCookie(pageBase, "legacy=old")
                }

                // User 1 + Source A loads via BackstageWebView -> saves stream_sid & js_flag into SourcePageCookies.
                val res = withTimeout(5_000) {
                    kotlinx.coroutines.withContext(EngineContext(1L)) {
                        BackstageWebView(
                            url = "$pageBase/watch/1",
                            javaScript = "document.title",
                            source = sourceA,
                        ).getStrResponse()
                    }
                }
                assertEquals("page-ok", res.body)

                val saved = Engine.store.getSourcePageCookies(1L, sourceA.cookieScope(), "$pageBase/watch/1".toHttpUrl())
                    .associateBy { it.name }
                assertNull(saved["legacy"], "Unchanged legacy cookie must not be duplicated into SourcePageCookies")
                assertEquals("secret-user1", saved["stream_sid"]?.value)
                assertTrue(saved["stream_sid"]?.httpOnly == true)
                assertEquals("enabled", saved["js_flag"]?.value)
                assertFalse(saved["js_flag"]?.httpOnly == true)

                // Subsequent BackstageWebView by same user + same source receives saved scoped cookies + explicit header override.
                withTimeout(5_000) {
                    kotlinx.coroutines.withContext(EngineContext(1L)) {
                        BackstageWebView(
                            url = "$pageBase/watch/2",
                            javaScript = "document.title",
                            headerMap = mapOf("Cookie" to "js_flag=override"),
                            source = sourceA,
                        ).getStrResponse()
                    }
                }
                assertEquals(
                    mapOf("legacy" to "old", "stream_sid" to "secret-user1", "js_flag" to "override"),
                    seededCookiesPerLoad.last(),
                )

                // Subsequent HTTP request by User 1 + Source A sends both HttpOnly stream_sid and js_flag + legacy.
                kotlinx.coroutines.withContext(EngineContext(1L)) {
                    AnalyzeUrl("$pageBase/stream.m3u8", source = sourceA).getResponseAwait().close()
                }
                val user1SourceACookies = CookieStore.cookieToMap(lastHttpCookie.get().orEmpty())
                assertEquals("secret-user1", user1SourceACookies["stream_sid"])
                assertEquals("enabled", user1SourceACookies["js_flag"])
                assertEquals("old", user1SourceACookies["legacy"])

                // Script cookie API for User 1 + Source A exposes js_flag but hides HttpOnly stream_sid.
                EngineContext.with(EngineContext(1L)) {
                    val scriptCookies = sourceScriptCookies(sourceA)
                    assertEquals("enabled", scriptCookies.getKey("$pageBase/watch/1", "js_flag"))
                    assertEquals("", scriptCookies.getKey("$pageBase/watch/1", "stream_sid"))
                }

                // Isolation 1: Different user (User 2) + same Source A sees NONE of User 1's WebView cookies.
                lastHttpCookie.set(null)
                kotlinx.coroutines.withContext(EngineContext(2L)) {
                    AnalyzeUrl("$pageBase/stream.m3u8", source = sourceA).getResponseAwait().close()
                }
                assertTrue(lastHttpCookie.get().isNullOrEmpty(), "User 2 must not receive User 1's WebView cookies")

                // Isolation 2: Same user (User 1) + different Source B does NOT see Source A's scoped cookies.
                lastHttpCookie.set(null)
                kotlinx.coroutines.withContext(EngineContext(1L)) {
                    AnalyzeUrl("$pageBase/stream.m3u8", source = sourceB).getResponseAwait().close()
                }
                val user1SourceBCookies = CookieStore.cookieToMap(lastHttpCookie.get().orEmpty())
                assertNull(user1SourceBCookies["stream_sid"])
                assertNull(user1SourceBCookies["js_flag"])
                assertEquals("old", user1SourceBCookies["legacy"])

                // Isolation 3: Same user (User 1) + same Source A requesting a different host (localhost vs 127.0.0.1) does NOT receive host-bound cookies.
                lastHttpCookie.set(null)
                kotlinx.coroutines.withContext(EngineContext(1L)) {
                    AnalyzeUrl("$otherHostBase/stream.m3u8", source = sourceA).getResponseAwait().close()
                }
                val otherHostCookies = CookieStore.cookieToMap(lastHttpCookie.get().orEmpty())
                assertNull(otherHostCookies["stream_sid"])
                assertNull(otherHostCookies["js_flag"])
            }
        } finally {
            Engine.webViewProvider = prevProvider
            Engine.store = prevStore
            NetworkGuard.resetForTests()
            cdpServer.stop(0, 1000)
            httpUpstream.stop(0)
            dir.deleteRecursively()
        }
    }
}
