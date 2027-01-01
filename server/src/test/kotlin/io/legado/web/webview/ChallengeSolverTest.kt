package io.legado.web.webview

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import com.sun.net.httpserver.HttpServer
import io.legado.app.help.CacheManager
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.WebViewProvider
import io.legado.app.help.http.CookieStore
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.NetworkUtils
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class ChallengeSolverTest {

    private fun res(code: Int, header: Pair<String, String>? = null): Response =
        Response.Builder()
            .request(Request.Builder().url("https://book.example.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .apply { header?.let { header(it.first, it.second) } }
            .build()

    private val cfPage = "<!DOCTYPE html><html><head><title>Just a moment...</title></head>" +
        "<body><script>window._cf_chl_opt={}</script></body></html>"

    @Test
    fun detectsChallengePages() {
        assertTrue(ChallengeSolver.isChallenge(res(503), cfPage))
        assertTrue(ChallengeSolver.isChallenge(res(403), "<form action=\"/cdn-cgi/challenge-platform/h/b\">"))
        assertTrue(ChallengeSolver.isChallenge(res(429), "checking your browser before accessing"))
        // cf-mitigated 头不看状态码和内容
        assertTrue(ChallengeSolver.isChallenge(res(200, "cf-mitigated" to "challenge"), null))
    }

    @Test
    fun ignoresOrdinaryResponses() {
        // 正常页面里出现特征文字不算
        assertFalse(ChallengeSolver.isChallenge(res(200), cfPage))
        assertFalse(ChallengeSolver.isChallenge(res(404), cfPage))
        // 普通的 403 / 503
        assertFalse(ChallengeSolver.isChallenge(res(403), "<h1>Forbidden</h1>"))
        assertFalse(ChallengeSolver.isChallenge(res(503), null))
        // 特征只在开头 32KB 内查找
        assertFalse(ChallengeSolver.isChallenge(res(503), "x".repeat(32 * 1024) + cfPage))
    }

    @Test
    fun providerCancellationIsNotConvertedToUnsolvedChallenge() = runBlocking {
        val previous = Engine.webViewProvider
        val previousScope = ChallengeSolver.scope
        val testScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        ChallengeSolver.scope = testScope
        Engine.webViewProvider = object : WebViewProvider {
            override suspend fun load(request: WebViewProvider.Request): WebViewProvider.Result {
                throw CancellationException("browser cancelled")
            }
        }
        try {
            val error = assertFailsWith<CancellationException> {
                ChallengeSolver.solve(null, "https://cancelled-challenge.example/", null)
            }
            kotlin.test.assertEquals("browser cancelled", error.message)
        } finally {
            Engine.webViewProvider = previous
            ChallengeSolver.scope = previousScope
            testScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun detectsAndExtractsHttp200StaticJsCookieInterstitialWithoutFalsePositives() {
        val staticGate = """<!doctype html><html><head><title>加载中</title></head><body>
            |<p id="m">加载中…</p><noscript><p>请开启 JavaScript 后刷新页面。</p></noscript>
            |<script>(function(){var d=document;d.cookie="_gate=abc123def456; Max-Age=172800; Path=/; SameSite=Lax; Secure";location.replace(location.href)})();</script>
            |</body></html>""".trimMargin()
        val htmlRes = res(200, "Content-Type" to "text/html; charset=utf-8")
        assertTrue(ChallengeSolver.isJsCookieChallenge(htmlRes, staticGate))
        assertTrue(ChallengeSolver.isChallenge(htmlRes, staticGate))
        assertEquals("_gate=abc123def456", ChallengeSolver.extractStaticJsChallengeCookies(htmlRes, staticGate))

        // 动态计算的 Cookie 仍识别为质询页，但不强行抽取半截字面量，交由浏览器执行
        val dynamicGate = """<!doctype html><html><head><title>Loading</title></head><body>
            |<p>Checking…</p><script>document.cookie="tok=" + btoa("x") + "; Path=/"; location.reload();</script>
            |</body></html>""".trimMargin()
        assertTrue(ChallengeSolver.isChallenge(htmlRes, dynamicGate))
        assertNull(ChallengeSolver.extractStaticJsChallengeCookies(htmlRes, dynamicGate))

        // 正常长正文页即使包含写 cookie 与跳转脚本也不能误判为拦截页
        val normalArticle = """<!doctype html><html><head><title>Chapter 1</title></head><body>
            |<article>${"这是一段普通的文章正文内容，用于确认正常页面不会被误判为轻量拦截页。".repeat(12)}</article>
            |<script>document.cookie="theme=dark; Path=/"; function go(){ location.href="/next"; }</script>
            |</body></html>""".trimMargin()
        assertFalse(ChallengeSolver.isChallenge(htmlRes, normalArticle))
        assertNull(ChallengeSolver.extractStaticJsChallengeCookies(htmlRes, normalArticle))
    }

    @Test
    fun analyzeUrlSolvesStaticJsCookieGateAndOverridesStaleCookie() = runBlocking {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/video/detail") { ex ->
            hits.incrementAndGet()
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val body = if (cookie.contains("_gate=fresh999")) {
                "<html><body><h1>Real Detail</h1><script>const _detail_={\"url\":\"/media/m3u8?id=1\"};</script></body></html>"
            } else {
                """<!doctype html><html><head><title>加载中</title></head><body><p>加载中…</p><script>(function(){var d=document;d.cookie="_gate=fresh999; Max-Age=3600; Path=/";location.replace(location.href)})();</script></body></html>"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val prevProvider = Engine.webViewProvider
        Engine.webViewProvider = null
        NetworkGuard.configure { "127.0.0.1" }
        try {
            val url = "http://127.0.0.1:${server.address.port}/video/detail"
            EngineContext.with(EngineContext(9901L)) {
                // 预置旧的过期 Cookie，验证重试时会用新提取的 Cookie 覆盖旧值
                CookieStore.replaceCookie(url, "_gate=stale000")
                val resp = AnalyzeUrl(url, coroutineContext = coroutineContext).getStrResponseAwait()
                assertEquals(200, resp.code())
                assertTrue(resp.body.orEmpty().contains("Real Detail"), "Expected real detail page after static cookie retry, got: ${resp.body}")
                assertEquals(2, hits.get())
                // 第二次请求直接带上持久化后的新 Cookie，一次命中
                val resp2 = AnalyzeUrl(url, coroutineContext = coroutineContext).getStrResponseAwait()
                assertTrue(resp2.body.orEmpty().contains("Real Detail"))
                assertEquals(3, hits.get())
            }
        } finally {
            Engine.webViewProvider = prevProvider
            NetworkGuard.resetForTests()
            server.stop(0)
        }
    }

    @Test
    fun staleSessionCookieDoesNotShadowFreshJsGateCookieAndTwoStepGateSucceeds() = runBlocking {
        val hits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/video/two-step") { ex ->
            hits.incrementAndGet()
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val body = when {
                cookie.contains("_gate=step2") ->
                    "<html><body><h1>Unlocked Video</h1></body></html>"
                cookie.contains("_gate=step1") ->
                    """<!doctype html><html><head><title>加载中</title></head><body><p>加载中…</p><script>(function(){var d=document;d.cookie="_gate=step2; Path=/";location.replace(location.href)})();</script></body></html>"""
                else ->
                    """<!doctype html><html><head><title>加载中</title></head><body><p>加载中…</p><script>(function(){var d=document;d.cookie="_gate=step1; Path=/";location.replace(location.href)})();</script></body></html>"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val prevProvider = Engine.webViewProvider
        Engine.webViewProvider = null
        NetworkGuard.configure { "127.0.0.1" }
        try {
            val url = "http://127.0.0.1:${server.address.port}/video/two-step"
            val domain = NetworkUtils.getSubDomain(url)
            EngineContext.with(EngineContext(9902L)) {
                // 预置旧的内存 sessionCookie（此前会覆盖持久化 Cookie）与无关会话 Cookie
                CacheManager.putMemory("${domain}_session_cookie", "_gate=expired_sess; sid=keep123")
                val resp = AnalyzeUrl(url, coroutineContext = coroutineContext).getStrResponseAwait()
                assertEquals(200, resp.code())
                assertTrue(resp.body.orEmpty().contains("Unlocked Video"), "Expected unlocked content after 2-step gate, got: ${resp.body}")
                assertEquals(3, hits.get())
                // 无关的 sid 会话 Cookie 应保留，而 _gate 必须更新为 step2
                val merged = CookieStore.getCookie(url)
                assertTrue(merged.contains("_gate=step2"), "Expected updated _gate=step2 in $merged")
                assertTrue(merged.contains("sid=keep123"), "Unrelated session cookie should remain in $merged")
            }
        } finally {
            Engine.webViewProvider = prevProvider
            NetworkGuard.resetForTests()
            server.stop(0)
        }
    }
}
