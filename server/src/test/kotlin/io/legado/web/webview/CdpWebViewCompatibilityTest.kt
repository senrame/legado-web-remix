package io.legado.web.webview

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.http.BackstageWebView
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CdpWebViewCompatibilityTest {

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

    private suspend fun DefaultWebSocketServerSession.emitRequest(
        url: String,
        type: String = "Media",
        frameId: String = "target-main",
        redirectResponse: Boolean = false,
    ) {
        emit("Network.requestWillBeSent", JsonObject().apply {
            addProperty("type", type)
            addProperty("frameId", frameId)
            add("request", JsonObject().apply { addProperty("url", url) })
            if (redirectResponse) add("redirectResponse", JsonObject().apply { addProperty("status", 302) })
        })
    }

    @Test
    fun snifferExecutesJavaScriptAfterPageLoadAndDelayToTriggerMedia() = runBlocking {
        val loadedAt = AtomicLong()
        val evaluatedAt = AtomicLong()
        val evaluatedParams = CompletableDeferred<JsonObject>()
        val disposed = CompletableDeferred<String>()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emitRequest("https://example.test/watch/1", type = "Document")
                    loadedAt.set(System.nanoTime())
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    evaluatedAt.set(System.nanoTime())
                    evaluatedParams.complete(params)
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("type", "undefined") })
                    })
                    emitRequest("https://cdn.example.test/hls/master.m3u8", type = "XHR")
                    true
                }
                "Target.disposeBrowserContext" -> {
                    disposed.complete(params.get("browserContextId").asString)
                    false
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-sniffer-js-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/watch/1",
                            html = null,
                            javaScript = "document.querySelector('.play').click()",
                            headerMap = null,
                            sourceRegex = ".*\\.m3u8.*",
                            delayTime = 200,
                        )
                    )
                }
                assertEquals("https://cdn.example.test/hls/master.m3u8", result.body)
                assertEquals("https://cdn.example.test/hls/master.m3u8", result.url)
                val evalParams = evaluatedParams.await()
                assertEquals("document.querySelector('.play').click()", evalParams.get("expression").asString)
                assertFalse(evalParams.get("returnByValue").asBoolean)
                assertFalse(evalParams.get("awaitPromise").asBoolean)
                val waitedMs = (evaluatedAt.get() - loadedAt.get()) / 1_000_000L
                assertTrue(waitedMs >= 260L, "Expected delay >= ~300ms (100 + 200), got ${waitedMs}ms")
                assertEquals("ctx-1", withTimeout(2_000) { disposed.await() })
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun snifferCapturesStaticMediaImmediatelyWithoutWaitingForDelayOrJs() = runBlocking {
        val evalCount = AtomicInteger()
        val disposed = CompletableDeferred<String>()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emitRequest("https://cdn.example.test/video/static.mp4", type = "Media")
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    evalCount.incrementAndGet()
                    reply(request)
                    true
                }
                "Target.disposeBrowserContext" -> {
                    disposed.complete(params.get("browserContextId").asString)
                    false
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-sniffer-static-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val startNs = System.nanoTime()
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/static",
                            html = null,
                            javaScript = "window.__shouldNotRun()",
                            headerMap = null,
                            sourceRegex = ".*\\.mp4$",
                            delayTime = 3_000,
                        )
                    )
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertEquals("https://cdn.example.test/video/static.mp4", result.body)
                assertTrue(elapsedMs < 1_500L, "Static media should return without waiting delayTime, got ${elapsedMs}ms")
                assertEquals(0, evalCount.get())
                assertEquals("ctx-1", withTimeout(2_000) { disposed.await() })
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun snifferOverrideUrlIgnoresInitialPageAndSurvivesNavigationContextDestruction() = runBlocking {
        val server = startFakeCdp { method, request ->
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emitRequest("https://example.test/entry", type = "Document")
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    send(Frame.Text(JsonObject().apply {
                        add("id", request.get("id"))
                        add("error", JsonObject().apply { addProperty("message", "Execution context was destroyed.") })
                    }.toString()))
                    emitRequest("https://target.example.test/player?id=7", type = "Document")
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-sniffer-override-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/entry",
                            html = null,
                            javaScript = "location.href = 'https://target.example.test/player?id=7'",
                            headerMap = null,
                            overrideUrlRegex = "https://.*",
                        )
                    )
                }
                assertEquals("https://target.example.test/player?id=7", result.body)
                assertEquals("https://target.example.test/player?id=7", result.url)
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun snifferOverrideUrlCapturesFrameRequestedCustomScheme() = runBlocking {
        val server = startFakeCdp { method, request ->
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    reply(request)
                    emit("Page.frameRequestedNavigation", JsonObject().apply {
                        addProperty("frameId", "target-main")
                        addProperty("reason", "scriptInitiated")
                        addProperty("url", "customscheme://play/42")
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-sniffer-scheme-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/entry",
                            html = null,
                            javaScript = "location.href = 'customscheme://play/42'",
                            headerMap = null,
                            overrideUrlRegex = "customscheme://.*",
                        )
                    )
                }
                assertEquals("customscheme://play/42", result.body)
                assertEquals("https://example.test/entry", result.url)
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun webJsRuleInjectsWindowResultAndOrdinaryHtmlDoesNot() = runBlocking {
        val recordedExpressions = Collections.synchronizedList(mutableListOf<String>())
        val fulfilledHtml = CompletableDeferred<String>()
        var injectedWindowResult: String? = null
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Fetch.requestPaused", JsonObject().apply {
                        addProperty("requestId", "doc-1")
                        addProperty("frameId", "target-main")
                        addProperty("resourceType", "Document")
                        add("request", JsonObject().apply { addProperty("url", params.get("url").asString) })
                    })
                    true
                }
                "Fetch.fulfillRequest" -> {
                    val decoded = Base64.getDecoder().decode(params.get("body").asString).decodeToString()
                    if (!fulfilledHtml.isCompleted) fulfilledHtml.complete(decoded)
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    recordedExpressions.add(expr)
                    if (expr.startsWith("window.result = ")) {
                        val literal = expr.removePrefix("window.result = ").removeSuffix("; void 0;")
                        injectedWindowResult = JsonParser.parseString(literal).asString
                        reply(request)
                    } else if (expr == "location.href") {
                        reply(request, JsonObject().apply {
                            add("result", JsonObject().apply { addProperty("value", "https://example.test/chapter/1") })
                        })
                    } else {
                        val value = if (injectedWindowResult != null) {
                            "got:$injectedWindowResult"
                        } else {
                            "undefined"
                        }
                        reply(request, JsonObject().apply {
                            add("result", JsonObject().apply { addProperty("value", value) })
                        })
                    }
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-webjs-rule-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        val previousProvider = Engine.webViewProvider
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                Engine.webViewProvider = provider
                val html = "<html><body><div class='title'>Line 1 \"quoted\"</div></body></html>"
                val analyzeRule = AnalyzeRule()
                analyzeRule.setContent(html, "https://example.test/chapter/1")
                val ruleOutput = withTimeout(5_000) {
                    analyzeRule.getString("class.title@text\n@webjs:JSON.parse(window.result)")
                }
                assertEquals(html, withTimeout(2_000) { fulfilledHtml.await() })
                assertEquals("""got:"Line 1 \"quoted\""""", ruleOutput)
                assertTrue(recordedExpressions.any { it.startsWith("window.result = ") })

                // Ordinary HTML request (isRule = false) must never inject window.result even when result is provided.
                injectedWindowResult = null
                recordedExpressions.clear()
                val ordinary = withTimeout(5_000) {
                    BackstageWebView(
                        url = "https://example.test/chapter/1",
                        html = html,
                        javaScript = "typeof window.result",
                        result = "should-not-leak",
                        isRule = false,
                    ).getStrResponse()
                }
                assertEquals("undefined", ordinary.body)
                assertFalse(recordedExpressions.any { it.startsWith("window.result = ") })
            }
        } finally {
            Engine.webViewProvider = previousProvider
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun delayedPageUsesProgressiveBackoffFasterThanFixedOneSecondRetries() = runBlocking {
        val loadedAt = AtomicLong()
        val evalTimes = Collections.synchronizedList(mutableListOf<Long>())
        val attempts = AtomicInteger()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    loadedAt.set(System.nanoTime())
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    if (expr == "location.href") {
                        reply(request, JsonObject().apply {
                            add("result", JsonObject().apply { addProperty("value", "https://example.test/delayed") })
                        })
                    } else {
                        evalTimes.add(System.nanoTime())
                        when (attempts.incrementAndGet()) {
                            1 -> reply(request, JsonObject().apply {
                                add("result", JsonObject().apply { add("value", JsonNull.INSTANCE) })
                            })
                            2 -> reply(request, JsonObject().apply {
                                add("result", JsonObject().apply { addProperty("value", "") })
                            })
                            3 -> reply(request, JsonObject().apply {
                                add("exceptionDetails", JsonObject().apply { addProperty("text", "ReferenceError") })
                                add("result", JsonObject().apply { addProperty("value", "thrown-string-must-be-ignored") })
                            })
                            else -> reply(request, JsonObject().apply {
                                add("result", JsonObject().apply { addProperty("value", "hydrated-content") })
                            })
                        }
                    }
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-progressive-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/delayed",
                            html = null,
                            javaScript = "document.querySelector('#content')?.innerText",
                            headerMap = null,
                        )
                    )
                }
                assertEquals("hydrated-content", result.body)
                assertEquals(4, evalTimes.size)
                val firstWaitMs = (evalTimes[0] - loadedAt.get()) / 1_000_000L
                val totalAfterLoadMs = (evalTimes[3] - loadedAt.get()) / 1_000_000L
                val gap1Ms = (evalTimes[1] - evalTimes[0]) / 1_000_000L
                val gap2Ms = (evalTimes[2] - evalTimes[1]) / 1_000_000L
                val gap3Ms = (evalTimes[3] - evalTimes[2]) / 1_000_000L
                // Initial wait ~100ms (not 1000ms), then progressive 200ms + 400ms + 600ms (~1300ms total vs ~4000ms previously).
                assertTrue(firstWaitMs in 60L..700L, "Expected initial wait ~100ms, got ${firstWaitMs}ms")
                assertTrue(totalAfterLoadMs in 1_100L..2_600L, "Expected progressive total ~1300ms, got ${totalAfterLoadMs}ms")
                assertTrue(gap1Ms >= 150L, "Expected first retry interval ~200ms, got ${gap1Ms}ms")
                assertTrue(gap2Ms >= 320L, "Expected second retry interval ~400ms, got ${gap2Ms}ms")
                assertTrue(gap3Ms >= 500L, "Expected third retry interval ~600ms, got ${gap3Ms}ms")
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringSnifferDelayStopsJsAndDisposesBrowserContext() = runBlocking {
        val navigated = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<String>()
        val evalCount = AtomicInteger()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    navigated.complete(Unit)
                    true
                }
                "Runtime.evaluate" -> {
                    evalCount.incrementAndGet()
                    reply(request)
                    true
                }
                "Target.disposeBrowserContext" -> {
                    disposed.complete(params.get("browserContextId").asString)
                    false
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-cancel-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val job = async {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/cancel",
                            html = null,
                            javaScript = "triggerLater()",
                            headerMap = null,
                            sourceRegex = ".*\\.m3u8.*",
                            delayTime = 2_000,
                        )
                    )
                }
                withTimeout(3_000) { navigated.await() }
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertEquals("ctx-1", withTimeout(3_000) { disposed.await() })
                delay(150)
                assertEquals(0, evalCount.get())
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun timeoutsCleanUpContextInSnifferExplicitTimeoutAndEvalExhaustion() = runBlocking {
        val disposed = Collections.synchronizedList(mutableListOf<String>())
        val evalCount = AtomicInteger()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    evalCount.incrementAndGet()
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { add("value", JsonNull.INSTANCE) })
                    })
                    true
                }
                "Target.disposeBrowserContext" -> {
                    disposed.add(params.get("browserContextId").asString)
                    false
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-timeout-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                // 1. Default sniffer timeout throws the expected NoStackTraceException message.
                provider.timing = CdpWebViewProvider.TimingConfig(
                    defaultPageTimeoutMs = 5_000L,
                    defaultSnifferTimeoutMs = 250L,
                    baseDelayMs = 20L,
                )
                val snifferErr = assertFailsWith<NoStackTraceException> {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/timeout-sniffer",
                            html = null,
                            javaScript = "noop()",
                            headerMap = null,
                            sourceRegex = ".*\\.m3u8.*",
                        )
                    )
                }
                assertEquals("webView 未嗅探到匹配的地址", snifferErr.message)

                // 2. Explicit request.timeout enforces TimeoutCancellationException.
                assertFailsWith<TimeoutCancellationException> {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/timeout-explicit",
                            html = null,
                            javaScript = "noop()",
                            headerMap = null,
                            sourceRegex = ".*\\.m3u8.*",
                            timeout = 200L,
                        )
                    )
                }

                // 3. Normal eval retry exhaustion throws NoStackTraceException("js执行超时").
                evalCount.set(0)
                provider.timing = CdpWebViewProvider.TimingConfig(
                    defaultPageTimeoutMs = 5_000L,
                    baseDelayMs = 10L,
                    evalRetryIntervalsMs = listOf(10L, 20L),
                    maxEvalRetries = 3,
                )
                val evalErr = assertFailsWith<NoStackTraceException> {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/timeout-eval",
                            html = null,
                            javaScript = "document.querySelector('#missing')",
                            headerMap = null,
                        )
                    )
                }
                assertEquals("js执行超时", evalErr.message)
                assertEquals(4, evalCount.get())
                assertEquals(3, disposed.size)
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyHtmlStringStillLoadsTargetUrlWithoutFulfillingBlankDocument() = runBlocking {
        val fulfilled = AtomicInteger()
        val server = startFakeCdp { method, request ->
            when (method) {
                "Fetch.enable" -> {
                    val patterns = request.getAsJsonObject("params").getAsJsonArray("patterns")
                    // When NetworkGuard is off and html is empty, Fetch.enable should not be requested at all.
                    assertFalse(patterns.size() > 0 && patterns[0].asJsonObject.get("resourceType")?.asString == "Document")
                    reply(request)
                    true
                }
                "Fetch.fulfillRequest" -> {
                    fulfilled.incrementAndGet()
                    reply(request)
                    true
                }
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", "loaded-from-url") })
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-empty-html-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        NetworkGuard.resetForTests()
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                provider.timing = CdpWebViewProvider.TimingConfig(baseDelayMs = 10L)
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/real-page",
                            html = "",
                            javaScript = "document.title",
                            headerMap = null,
                        )
                    )
                }
                assertEquals("loaded-from-url", result.body)
                assertEquals(0, fulfilled.get())
            }
        } finally {
            NetworkGuard.resetForTests()
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun snifferResetsScheduledJsWhenPageRedirectsAndReloads() = runBlocking {
        val evalCount = AtomicInteger()
        val secondLoadAt = AtomicLong()
        val evaluatedAt = AtomicLong()
        val server = startFakeCdp { method, request ->
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    delay(80)
                    secondLoadAt.set(System.nanoTime())
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    evalCount.incrementAndGet()
                    evaluatedAt.set(System.nanoTime())
                    reply(request)
                    emitRequest("https://cdn.example.test/after-redirect.m3u8", type = "XHR")
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-sniffer-redirect-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                val result = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/redirect",
                            html = null,
                            javaScript = "triggerPlay()",
                            headerMap = null,
                            sourceRegex = ".*\\.m3u8$",
                            delayTime = 200,
                        )
                    )
                }
                assertEquals("https://cdn.example.test/after-redirect.m3u8", result.body)
                assertEquals(1, evalCount.get())
                val waitedAfterSecondLoadMs = (evaluatedAt.get() - secondLoadAt.get()) / 1_000_000L
                assertTrue(
                    waitedAfterSecondLoadMs >= 260L,
                    "Expected JS to run after second page load + delay (~300ms), got ${waitedAfterSecondLoadMs}ms",
                )
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringNormalEvalRetryDisposesBrowserContext() = runBlocking {
        val firstEval = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<String>()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    firstEval.complete(Unit)
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { add("value", JsonNull.INSTANCE) })
                    })
                    true
                }
                "Target.disposeBrowserContext" -> {
                    disposed.complete(params.get("browserContextId").asString)
                    false
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-cancel-normal-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                provider.timing = CdpWebViewProvider.TimingConfig(
                    baseDelayMs = 10L,
                    evalRetryIntervalsMs = listOf(2_000L),
                )
                val job = async {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/cancel-normal",
                            html = null,
                            javaScript = "document.querySelector('#late')?.textContent",
                            headerMap = null,
                        )
                    )
                }
                withTimeout(3_000) { firstEval.await() }
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertEquals("ctx-1", withTimeout(3_000) { disposed.await() })
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun defaultHtmlScrapingKeepsSettleWaitWhileExplicitDelayUsesBasePlusDelay() = runBlocking {
        val loadedAt = AtomicLong()
        val evaluatedAt = AtomicLong()
        val server = startFakeCdp { method, request ->
            val params = request.getAsJsonObject("params")
            when (method) {
                "Page.navigate" -> {
                    reply(request)
                    loadedAt.set(System.nanoTime())
                    emit("Page.loadEventFired")
                    true
                }
                "Runtime.evaluate" -> {
                    val expr = params.get("expression").asString
                    if (expr != "location.href") evaluatedAt.set(System.nanoTime())
                    reply(request, JsonObject().apply {
                        add("result", JsonObject().apply { addProperty("value", "<html>ok</html>") })
                    })
                    true
                }
                else -> false
            }
        }
        val dir = Files.createTempDirectory("cdp-html-delay-").toFile()
        val endpoint = "ws://127.0.0.1:${server.engine.resolvedConnectors().single().port}/cdp"
        try {
            CdpWebViewProvider({ endpoint }, BrowserContexts(dir.resolve("contexts"))).use { provider ->
                // Default HTML scraping (javaScript = null, delayTime = 0) waits ~1000ms (100 + 900).
                val defaultHtml = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/spa",
                            html = null,
                            javaScript = null,
                            headerMap = null,
                        )
                    )
                }
                assertEquals("<html>ok</html>", defaultHtml.body)
                val defaultWaitMs = (evaluatedAt.get() - loadedAt.get()) / 1_000_000L
                assertTrue(defaultWaitMs >= 900L, "Expected default HTML wait ~1000ms, got ${defaultWaitMs}ms")

                // Explicit delayTime > 0 with javaScript = null waits 100 + delayTime (not 1000 + delayTime).
                val explicitDelay = withTimeout(5_000) {
                    provider.load(
                        WebViewProvider.Request(
                            url = "https://example.test/spa",
                            html = null,
                            javaScript = null,
                            headerMap = null,
                            delayTime = 200,
                        )
                    )
                }
                assertEquals("<html>ok</html>", explicitDelay.body)
                val explicitWaitMs = (evaluatedAt.get() - loadedAt.get()) / 1_000_000L
                assertTrue(
                    explicitWaitMs in 260L..850L,
                    "Expected explicit delayTime=200 wait ~300ms (100+200), got ${explicitWaitMs}ms",
                )
            }
        } finally {
            server.stop(0, 1000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun jsStringLiteralEscapesUnicodeLineSeparatorsAndQuotes() {
        val raw = "a\"b\\c\nd\u2028e\u2029f"
        val literal = CdpWebViewProvider.jsStringLiteral(raw)
        assertFalse(literal.contains('\u2028'))
        assertFalse(literal.contains('\u2029'))
        assertEquals(raw, JsonParser.parseString(literal).asString)
    }

    @Test
    fun backstageWebViewForwardsRuleResultIsRuleAndTimeout() = runBlocking {
        val previous = Engine.webViewProvider
        var captured: WebViewProvider.Request? = null
        Engine.webViewProvider = object : WebViewProvider {
            override suspend fun load(request: WebViewProvider.Request): WebViewProvider.Result {
                captured = request
                return WebViewProvider.Result("https://example.test/book", "[\"a\",\"b\"]")
            }
        }
        try {
            val rule = AnalyzeRule()
            rule.setContent("<div><p>one</p><p>two</p></div>", "https://example.test/book")
            val list = rule.getStringList("p@text\n@webjs:JSON.parse(window.result)")
            assertEquals(listOf("a", "b"), list)
            val req = checkNotNull(captured)
            assertEquals(true, req.isRule)
            assertEquals(10_000L, req.timeout)
            val parsed = JsonParser.parseString(checkNotNull(req.ruleResult)).asJsonArray
            assertEquals(listOf("one", "two"), parsed.map { it.asString })
        } finally {
            Engine.webViewProvider = previous
        }
    }
}
