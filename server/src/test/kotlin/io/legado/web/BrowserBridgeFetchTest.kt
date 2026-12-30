package io.legado.web

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.MemoryEngineStore
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.engine.sourceScriptCookies
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.GSON
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.db.BookSources
import io.legado.web.db.Cookies
import io.legado.web.db.DbEngineStore
import io.legado.web.db.EngineCaches
import io.legado.web.db.RssSources
import io.legado.web.db.SourcePageCookieJars
import io.legado.web.db.Users
import io.legado.web.security.NetworkGuard
import io.legado.web.service.BrowserBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserBridgeFetchTest {
    private companion object {
        const val SOURCE = "source.fixture.test"
        const val ASSETS = "assets.fixture.test"
    }

    private data class Seen(val host: String, val path: String, val method: String, val body: String,
        val cookie: String?, val auth: String?, val custom: String?, val referer: String?)

    private class Fixture(val port: Int, val bridge: BrowserBridge, val token: String, val seen: List<Seen>,
        val source: BookSource, val listener: Channel<String>) {
        fun url(path: String, host: String = SOURCE) = "http://$host:$port$path"

        fun fetch(path: String, method: String = "GET", body: String? = null, host: String = SOURCE): BrowserBridge.ProxyResponse =
            bridge.fetch(711L, token, BrowserBridge.ProxyRequest(url(path, host), method,
                headers = mapOf("Authorization" to "fixture-auth", "X-Fixture" to "fixture-header", "Cookie" to "ignored=value"),
                body = body?.let { Base64.getEncoder().encodeToString(it.toByteArray()) }, referer = url("/page")))

        fun normalCookies(url: String, userId: Long = 711L, source: BookSource = this.source): Map<String, String> =
            runBlocking(EngineContext(userId)) {
                AnalyzeUrl("$url,{\"dnsIp\":\"127.0.0.1\"}", source = source).getStrResponseAwait(useWebView = false)
                CookieStore.cookieToMap(seen.last().cookie.orEmpty())
            }

        fun withLoginPage(url: String, test: (BrowserBridge.BrowserEvent) -> Unit) = runBlocking {
            val context = EngineContext(711L).apply { allowPageFallback = true }
            val opened = async(Dispatchers.IO + context) {
                bridge.getVerificationResult(source, url, "Fixture login", true, "<a href='${this@Fixture.url("/", ASSETS)}'>Assets</a>")
            }
            try {
                val event = GSON.fromJson(withTimeout(5_000) { listener.receive() }, BrowserBridge.BrowserEvent::class.java)
                try {
                    assertTrue(event.proxy)
                    test(event)
                } finally {
                    bridge.submit(711L, event.token, BrowserBridge.BrowserResult(cancel = true))
                }
                assertEquals(url to "", opened.await())
                assertFailsWith<NotFoundException> {
                    bridge.fetch(711L, event.token, BrowserBridge.ProxyRequest(url))
                }
            } finally {
                context.cancelled = true
            }
        }
    }

    private fun withFixture(startingHost: String = SOURCE, test: (Fixture) -> Unit) {
        val loopback = byteArrayOf(127, 0, 0, 1)
        val hosts = setOf(SOURCE, ASSETS, "outside.test")
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(loopback), 0), 0)
        val seen = CopyOnWriteArrayList<Seen>()
        val port = server.address.port
        server.createContext("/") { exchange ->
            exchange.use {
                val headers = exchange.requestHeaders
                val path = exchange.requestURI.path
                val host = headers.getFirst("Host").substringBefore(':')
                seen += Seen(host, path, exchange.requestMethod,
                    exchange.requestBody.readAllBytes().decodeToString(), headers.getFirst("Cookie"),
                    headers.getFirst("Authorization"), headers.getFirst("X-Fixture"), headers.getFirst("Referer"))
                val redirect = when (path) {
                    "/forward" -> 302 to "/next"
                    "/next" -> 302 to "http://$ASSETS:$port/final"
                    "/outside" -> 302 to "http://outside.test:$port/final"
                    "/repeat" -> 302 to "/repeat"
                    "/post" -> 307 to "/echo"
                    "/submit" -> 302 to "http://$ASSETS:$port/echo"
                    "/cross-post" -> 307 to "http://$ASSETS:$port/echo"
                    else -> null
                }
                if (path == "/forward") exchange.responseHeaders.add("Set-Cookie", "step=ok; Path=/")
                if (path == "/final") exchange.responseHeaders.add("Set-Cookie", "done=ok; Path=/")
                if (path == "/login") {
                    val name = host.substringBefore('.')
                    exchange.responseHeaders.add("Set-Cookie", "sid=$name; Path=/")
                    exchange.responseHeaders.add("Set-Cookie", "private=$name; Path=/; HttpOnly")
                    if (host == ASSETS) exchange.responseHeaders.add("Set-Cookie", "locale=fixture; Domain=fixture.test; Path=/")
                }
                if (path == "/account/refresh") {
                    exchange.responseHeaders.add("Set-Cookie", "login=renewed; Domain=fixture.test; Path=/account; Max-Age=3600")
                }
                if (redirect != null) exchange.responseHeaders.add("Location", redirect.second)
                val bytes = "fixture".toByteArray()
                exchange.sendResponseHeaders(redirect?.first ?: 200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        val oldStore = Engine.store
        Engine.store = MemoryEngineStore()
        NetworkGuard.configure { (hosts + "127.0.0.1").joinToString(",") }
        val client = okHttpClient.newBuilder().proxy(Proxy.NO_PROXY).dns { host ->
            if (host !in hosts) throw UnknownHostException(host)
            listOf(InetAddress.getByAddress(host, loopback))
        }.build()
        val bridge = BrowserBridge(client)
        val listener = bridge.register(711L, null)
        try {
            server.start()
            val source = BookSource(bookSourceUrl = "http://$SOURCE:$port/", bookSourceName = "Fixture").apply { runtimeId = 1L }
            bridge.saveCookie(711L, source.bookSourceUrl, "legacy=owned")
            bridge.saveCookie(712L, source.bookSourceUrl, "other=isolated")
            EngineContext.with(EngineContext(711L)) {
                assertTrue(bridge.showBrowser(source, "http://$startingHost:$port/page", "<a href='http://$ASSETS:$port/'>Asset</a>", null))
            }
            val event = GSON.fromJson(listener.tryReceive().getOrThrow(), BrowserBridge.BrowserEvent::class.java)
            assertTrue(event.proxy)
            test(Fixture(port, bridge, event.token, seen, source, listener))
        } finally {
            for (userId in listOf(711L, 712L)) {
                EngineContext.with(EngineContext(userId)) { CookieStore.removeCookie("http://$SOURCE:$port/") }
            }
            bridge.unregister(711L, listener)
            server.stop(0)
            NetworkGuard.resetForTests()
            Engine.store = oldStore
        }
    }

    @Test
    fun keepsSameOriginHeadersAndReloadsCookiesForAuthorizedDestinations() = withFixture { f ->
        val response = f.fetch("/forward")
        assertEquals(listOf("/forward", "/next", "/final"), f.seen.map { it.path })
        val (first, next, final) = f.seen
        assertEquals("legacy=owned", first.cookie)
        assertTrue(assertNotNull(next.cookie).contains("step=ok"))
        assertEquals("fixture-auth", next.auth)
        assertEquals("fixture-header", next.custom)
        assertEquals(f.url("/page"), next.referer)
        assertEquals(ASSETS, final.host)
        assertNull(final.cookie)
        assertNull(final.auth)
        assertNull(final.custom)
        assertNull(final.referer)
        assertEquals(f.url("/final", ASSETS), response.url)
        assertEquals("done=ok", response.cookie)
        assertFalse("set-cookie" in response.headers)
    }

    @Test
    fun authorizesEveryHopAndChecksSessionOwnership() = withFixture { f ->
        assertFailsWith<ForbiddenException> {
            f.bridge.fetch(712L, f.token, BrowserBridge.ProxyRequest(f.url("/outside")))
        }
        assertTrue(f.seen.isEmpty())
        assertFailsWith<ForbiddenException> {
            f.bridge.setPageCookie(711L, f.token, BrowserBridge.PageCookie(f.url("/", "outside.test"), "page=fixture"))
        }
        f.bridge.setPageCookie(711L, f.token, BrowserBridge.PageCookie(f.url("/", ASSETS), "page=fixture"))
        assertFailsWith<ForbiddenException> { f.fetch("/outside") }
        assertEquals(listOf("/outside"), f.seen.map { it.path })
    }

    @Test
    fun preservesSameOriginPostRedirectsAndBoundsRedirectChains() = withFixture { f ->
        assertEquals(200, f.fetch("/post", "POST", "q=sample").status)
        assertEquals(listOf("POST" to "q=sample", "POST" to "q=sample"), f.seen.map { it.method to it.body })
        assertFailsWith<ForbiddenException> { f.fetch("/cross-post", "POST", "q=sample") }
        assertEquals(listOf("/post", "/echo", "/cross-post"), f.seen.map { it.path })
        assertEquals(200, f.fetch("/submit", "POST", "q=sample").status)
        assertEquals("GET" to "", f.seen.last().let { it.method to it.body })
        assertNull(f.seen.last().auth)
        assertFailsWith<ProtocolException> { f.fetch("/repeat") }
        assertEquals(21, f.seen.count { it.path == "/repeat" })
    }

    @Test
    fun keepsAuthorizedSiblingCookiesIndependentAcrossRequestsAndRedirects() = withFixture { f ->
        assertEquals("sid=source", f.fetch("/login").cookie)
        assertEquals(mapOf("sid" to "assets", "locale" to "fixture"), CookieStore.cookieToMap(f.fetch("/login", host = ASSETS).cookie))
        assertEquals(listOf("legacy=owned", null), f.seen.map { it.cookie })
        for (host in listOf(SOURCE, ASSETS)) {
            f.bridge.setPageCookie(711L, f.token, BrowserBridge.PageCookie(f.url("/page", host), "theme=${host.substringBefore('.')}"))
        }
        val response = f.fetch("/forward")
        val (first, next, final) = f.seen.takeLast(3)
        val expectedSource = mapOf("legacy" to "owned", "sid" to "source", "private" to "source", "theme" to "source")
        assertEquals(expectedSource, CookieStore.cookieToMap(assertNotNull(first.cookie)))
        assertEquals(expectedSource + ("step" to "ok"), CookieStore.cookieToMap(assertNotNull(next.cookie)))
        val expectedAssets = mapOf("sid" to "assets", "theme" to "assets", "locale" to "fixture")
        assertEquals(expectedAssets + ("private" to "assets"), CookieStore.cookieToMap(assertNotNull(final.cookie)))
        assertEquals(expectedAssets + ("done" to "ok"), CookieStore.cookieToMap(response.cookie))
        assertEquals(mapOf("sid" to "source", "theme" to "source", "step" to "ok"), CookieStore.cookieToMap(f.fetch("/echo").cookie))
        assertEquals("legacy=owned", EngineContext.with(EngineContext(711L)) { CookieStore.getCookie(f.url("/")) })
    }

    @Test
    fun aSiblingStartingPageDoesNotInheritLegacyCredentialsFromTheSource() = withFixture(startingHost = ASSETS) { f ->
        assertEquals("", f.fetch("/echo", host = ASSETS).cookie)
        assertEquals("", f.fetch("/echo").cookie)
        assertTrue(f.seen.all { it.cookie == null })
    }

    @Test
    fun handsOffLoginCookiesWhenProxyPageCloses() = withFixture { f ->
        f.withLoginPage(f.url("/page")) { event ->
            val login = f.bridge.fetch(711L, event.token, BrowserBridge.ProxyRequest(f.url("/login")))
            assertEquals("sid=source", login.cookie)
            f.bridge.setPageCookie(711L, event.token, BrowserBridge.PageCookie(f.url("/page"),
                "login=fixture; Domain=fixture.test; Path=/account; Max-Age=3600"))
            f.bridge.setPageCookie(711L, event.token, BrowserBridge.PageCookie(f.url("/page"), "locale=fixture"))
            f.bridge.setPageCookie(711L, event.token, BrowserBridge.PageCookie(f.url("/page"), "locale=; Path=/; Max-Age=0"))
            f.bridge.setPageCookie(711L, event.token, BrowserBridge.PageCookie(f.url("/page"), "secure=fixture; Secure; Path=/"))
        }

        val sameSource = f.source.copy().apply { runtimeId = f.source.runtimeId }
        val otherSource = f.source.copy().apply { runtimeId = 2L }
        fun normalRequest(url: String, userId: Long = 711L, source: BookSource = sameSource): Map<String, String> =
            f.normalCookies(url, userId, source)

        val account = f.url("/account/profile")
        val sourceCookies = mapOf("legacy" to "owned", "sid" to "source", "private" to "source")
        assertEquals(sourceCookies + ("login" to "fixture"), normalRequest(account))
        assertEquals(sourceCookies, normalRequest(f.url("/public")))
        assertEquals(mapOf("legacy" to "owned"), normalRequest(f.url("/account/profile", ASSETS)))
        assertEquals(mapOf("other" to "isolated"), normalRequest(account, userId = 712L))
        assertEquals(mapOf("legacy" to "owned"), normalRequest(account, source = otherSource))
        assertEquals(sourceCookies + ("login" to "fixture"), normalRequest(f.url("/account/refresh")))
        assertEquals(sourceCookies + ("login" to "renewed"), normalRequest(account))
        assertEquals(mapOf("legacy" to "owned"), normalRequest(f.url("/account/profile", ASSETS)))
        assertEquals(mapOf("legacy" to "owned"), normalRequest(account, source = otherSource))
        EngineContext.with(EngineContext(711L)) {
            fun read(source: BookSource, url: String, key: String) =
                source.evalJS("String(cookie.getKey(target, name))") {
                    this["target"] = url
                    this["name"] = key
                }
            assertEquals("renewed", read(sameSource, account, "login"))
            assertEquals("", read(otherSource, account, "login"))
            assertEquals("", read(sameSource, account, "private"))
        }
    }

    @Test
    fun scopedLoginCookiesSurviveDatabaseReopen() = withFixture { f ->
        val temp = Files.createTempDirectory("browser-cookie-reopen-").toFile()
        fun <T> withStore(test: (Database, DbEngineStore) -> T): T {
            val config = HikariConfig().apply {
                jdbcUrl = "jdbc:sqlite:${temp.resolve("engine.db").absolutePath}"
                maximumPoolSize = 1
                addDataSourceProperty("foreign_keys", "true")
            }
            return HikariDataSource(config).use { pool ->
                val database = Database.connect(pool)
                val previousStore = Engine.store
                val store = DbEngineStore(database)
                Engine.store = store
                try {
                    test(database, store)
                } finally {
                    Engine.store = previousStore
                    TransactionManager.closeAndUnregister(database)
                }
            }
        }
        val account = f.url("/account/profile")
        val page = f.url("/page").replace("http:", "https:")
        val sameSource = f.source.copy().apply { runtimeId = 1L }
        val otherSource = f.source.copy().apply { runtimeId = 2L }
        try {
            val saved = withStore { database, store ->
                transaction(database) {
                    SchemaUtils.create(Users, BookSources, RssSources, EngineCaches, Cookies)
                    for (userId in listOf(711L, 712L)) {
                        Users.insert {
                            it[id] = EntityID(userId, Users)
                            it[username] = "fixture-$userId"
                            it[passwordHash] = "unused"
                            it[createdAt] = 0L
                        }
                    }
                    BookSources.insert {
                        it[id] = EntityID(1L, BookSources)
                        it[ownerId] = 711L
                        it[url] = f.source.bookSourceUrl
                        it[name] = "Fixture"
                        it[json] = "{}"
                        it[createdAt] = 0L
                    }
                }
                store.putCookie(711L, "fixture.test", "legacy=owned")
                store.putCookie(712L, "fixture.test", "other=isolated")
                transaction(database) { SchemaUtils.create(SourcePageCookieJars) }
                f.withLoginPage(page) { event ->
                    f.bridge.fetch(711L, event.token, BrowserBridge.ProxyRequest(f.url("/login")))
                    fun write(cookie: String) = f.bridge.setPageCookie(711L, event.token, BrowserBridge.PageCookie(page, cookie))
                    write("settings=saved")
                    write("login=fixture; Domain=fixture.test; Path=/account; Max-Age=3600; SameSite=Lax")
                    write("secure=fixture; Secure; Path=/account; Max-Age=3600; SameSite=Strict")
                    write("short=fixture; Path=/account; Max-Age=1")
                }
                store.getSourcePageCookies(711L, f.source.cookieScope(), account.toHttpUrl()).associateBy { it.name }
            }
            withStore { database, store ->
                val restored = store.getSourcePageCookies(711L, sameSource.cookieScope(), account.toHttpUrl()).associateBy { it.name }
                assertEquals(saved, restored)
                assertFalse(restored.getValue("settings").persistent)
                assertTrue(restored.getValue("settings").hostOnly)
                assertTrue(restored.getValue("private").httpOnly)
                assertTrue(restored.getValue("secure").secure)
                assertEquals("Strict", restored.getValue("secure").sameSite)
                runBlocking { delay((saved.getValue("short").expiresAt - System.currentTimeMillis() + 1).coerceAtLeast(0)) }
                val expected = mapOf("legacy" to "owned", "settings" to "saved", "login" to "fixture", "sid" to "source", "private" to "source")
                assertEquals(expected, f.normalCookies(account, source = sameSource))
                assertEquals(expected - "login", f.normalCookies(f.url("/public"), source = sameSource))
                assertEquals(mapOf("legacy" to "owned"), f.normalCookies(f.url("/account/profile", ASSETS), source = sameSource))
                assertEquals(mapOf("other" to "isolated"), f.normalCookies(account, userId = 712L, source = sameSource))
                assertEquals(mapOf("legacy" to "owned"), f.normalCookies(account, source = otherSource))
                assertEquals("legacy=owned", store.getCookie(711L, "fixture.test"))
                EngineContext.with(EngineContext(711L)) {
                    fun read(url: String, key: String) = sameSource.evalJS("String(cookie.getKey(target, name))") {
                        this["target"] = url
                        this["name"] = key
                    }
                    assertEquals("fixture", read(account.replace("http:", "https:"), "secure"))
                    assertEquals("", read(account, "private"))
                    sourceScriptCookies(sameSource).removeCookie(account)
                }
                assertTrue(store.getSourcePageCookies(711L, sameSource.cookieScope(), account.toHttpUrl()).isEmpty())
                val target = account.toHttpUrl()
                store.updateSourcePageCookies(711L, sameSource.cookieScope(), target) { listOf(restored.getValue("short")) }
                store.cleanExpired()
                assertTrue(store.getSourcePageCookies(711L, sameSource.cookieScope(), target).isEmpty())
                store.updateSourcePageCookies(711L, sameSource.cookieScope(), target) { listOf(restored.getValue("login")) }
                transaction(database) { BookSources.deleteWhere { id eq 1L } }
                assertTrue(store.getSourcePageCookies(711L, sameSource.cookieScope(), target).isEmpty())
            }
        } finally {
            temp.deleteRecursively()
        }
    }
}
