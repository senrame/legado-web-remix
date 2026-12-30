package io.legado.web

import com.google.gson.JsonNull
import com.google.gson.JsonParser
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.legado.app.data.entities.RssSource
import io.legado.app.help.CacheManager
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.SourceCookieScope
import io.legado.app.help.http.CookieStore
import io.legado.app.utils.GSON
import io.legado.web.db.ApiKeys
import io.legado.web.db.BookSources
import io.legado.web.db.dbQuery
import io.legado.web.security.NetworkGuard
import io.legado.web.security.ScriptUrls
import io.legado.web.service.RssArticle
import io.legado.web.service.RssUpdate
import io.legado.web.webview.ChallengeSolver
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountAuditConsistencyTest {
    @Test
    fun deletingAnAccountClearsCredentialsAndKeepsOtherAccountsAndSharedObjects() = withApp {
        val admin = register("delete-admin")
        val target = createAccount(admin, "delete-target")
        val survivor = createAccount(admin, "delete-survivor")
        val keys = listOf(target, survivor).associateWith { account ->
            request(HttpMethod.Post, "/api/apikeys", account, mapOf("name" to "fixture")).json()["key"].asString
        }
        val publicId = dbQuery {
            BookSources.insertAndGetId {
                it[ownerId] = target.id
                it[url] = "https://example.invalid/books"
                it[name] = "Published fixture"
                it[json] = "{}"
                it[isPublic] = true
                it[createdAt] = 1L
            }.value
        }
        val sharedId = importFeed(admin, "shared")
        request(HttpMethod.Put, "/api/rss/$sharedId", admin, mapOf("config" to feed("shared"), "shared" to true)).assertOk()
        val targetSource = importFeed(target, "private")
        val update = RssUpdate(article, read = true, starred = true)
        request(HttpMethod.Put, "/api/rss/$sharedId/state", target, update).assertOk()
        request(HttpMethod.Put, "/api/rss/$sharedId/state", survivor, update).assertOk()

        val url = "https://example.invalid/".toHttpUrl()
        val source = SourceCookieScope(RssSource::class.java, sharedId, url.toString())
        val scriptUrl = "https://example.invalid/,<js>result</js>"
        val store = Engine.store
        for (account in keys.keys) {
            val value = "sid=${account.id}"
            EngineContext.with(EngineContext(account.id)) { CookieStore.setCookie(url.toString(), value) }
            store.putCookie(account.id, "webview|${url.host}", value)
            store.putCache(account.id, "fixture", value, 0)
            store.updateSourcePageCookies(account.id, source, url) { listOf(assertNotNull(Cookie.parse(url, value))) }
            ScriptUrls.remember(account.id, scriptUrl)
            assertTrue(ScriptUrls.isRemembered(account.id, scriptUrl))
            assertEquals(value, store.getCache(account.id, "fixture"))
            assertEquals(200, openShelf(keys.getValue(account)).status.value)
        }

        val path = "/api/admin/users/${target.id}"
        assertEquals(403, request(HttpMethod.Delete, path, survivor).status.value)
        assertEquals(400, request(HttpMethod.Delete, "/api/admin/users/${admin.id}", admin).status.value)
        repeat(2) { request(HttpMethod.Delete, path, admin).assertOk() }
        assertEquals(401, request(HttpMethod.Get, "/api/auth/me", target).status.value)
        assertEquals(401, openShelf(keys.getValue(target)).status.value)
        assertEquals(200, openShelf(keys.getValue(survivor)).status.value)
        assertEquals(listOf(survivor.id), dbQuery { ApiKeys.selectAll().map { it[ApiKeys.userId] } })

        val coldStore = io.legado.web.db.DbEngineStore()
        for (checkedStore in listOf(store, coldStore)) {
            assertNull(checkedStore.getCache(target.id, "fixture"))
            assertNull(checkedStore.getCookie(target.id, url.host))
            assertNull(checkedStore.getCookie(target.id, "webview|${url.host}"))
            assertTrue(checkedStore.getSourcePageCookies(target.id, source, url).isEmpty())
            assertEquals("sid=${survivor.id}", checkedStore.getCache(survivor.id, "fixture"))
            assertEquals("sid=${survivor.id}", checkedStore.getCookie(survivor.id, url.host))
            assertEquals("sid=${survivor.id}", checkedStore.getCookie(survivor.id, "webview|${url.host}"))
            assertEquals(survivor.id.toString(), checkedStore.getSourcePageCookies(survivor.id, source, url).single().value)
        }
        assertNull(EngineContext.with(EngineContext(target.id)) { CacheManager.getFromMemory("${url.host}_cookie") })
        assertEquals("sid=${survivor.id}", EngineContext.with(EngineContext(survivor.id)) {
            CacheManager.getFromMemory("${url.host}_cookie")
        })
        assertFalse(ScriptUrls.isRemembered(target.id, scriptUrl))
        assertTrue(ScriptUrls.isRemembered(survivor.id, scriptUrl))
        assertTrue(dbQuery { BookSources.selectAll().where { BookSources.id eq publicId }.single()[BookSources.isPublic] })
        assertEquals(404, request(HttpMethod.Get, "/api/rss/$targetSource/edit", admin).status.value)
        assertEquals(sharedId, favorites(survivor).single().asJsonObject["sourceId"].asLong)
    }

    @Test
    fun rssStateValidationAndBackupRoundTripAcrossAccounts() = withApp {
        val origin = register("restore-origin")
        val destination = createAccount(origin, "restore-destination")
        val originalId = importFeed(origin, "restore")
        val path = "/api/rss/$originalId/state"
        request(HttpMethod.Put, path, origin, RssUpdate(article, read = true, starred = true)).assertOk()
        val saved = favorites(origin).single().asJsonObject["article"].asJsonObject
        assertEquals("fixture-access", saved["access"].asString)
        val invalid = RssUpdate(article.copy(title = "  "), read = false, starred = true)
        assertEquals(400, request(HttpMethod.Put, path, origin, invalid).status.value)
        assertEquals(saved, favorites(origin).single().asJsonObject["article"])

        val exported = request(HttpMethod.Get, "/api/backup/export", origin)
        assertEquals(200, exported.status.value)
        val archive = exported.bodyAsBytes()
        val files = ZipInputStream(archive.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        assertTrue(files.keys.containsAll(listOf("rssSources.json", "rssStar.json", "webRssArticleStates.json")))
        assertFalse(files.values.any { "fixture-access" in it })
        repeat(2) {
            val response = client.request("/api/backup/import") {
                method = HttpMethod.Post
                bearerAuth(destination.token)
                contentType(ContentType.Application.Zip)
                setBody(archive)
            }
            assertTrue(response.json()["committed"].asBoolean)
        }
        val restored = favorites(destination).single().asJsonObject
        assertNotEquals(originalId, restored["sourceId"].asLong)
        assertEquals(saved.deepCopy().apply { add("access", JsonNull.INSTANCE) }, restored["article"])
        assertEquals(originalId, favorites(origin).single().asJsonObject["sourceId"].asLong)
    }

    private val article = RssArticle("a".repeat(64), "Fixture story", "https://example.invalid/story", "",
        "<p>Fixture story</p>", null, access = "fixture-access")

    private data class Account(val id: Long, val token: String)

    private fun credentials(username: String) = mapOf("username" to username, "password" to "fixture-password")

    private suspend fun ApplicationTestBuilder.register(name: String) =
        request(HttpMethod.Post, "/api/auth/register", body = credentials(name)).account()

    private suspend fun ApplicationTestBuilder.createAccount(admin: Account, name: String): Account {
        val created = request(HttpMethod.Post, "/api/admin/users", admin, credentials(name)).json()
        return request(HttpMethod.Post, "/api/auth/login", body = credentials(name)).account().also {
            assertEquals(created["id"].asLong, it.id)
        }
    }

    private suspend fun HttpResponse.account() = json().let {
        Account(it["user"].asJsonObject["id"].asLong, it["token"].asString)
    }

    private fun feed(name: String) = mapOf("sourceName" to name, "sourceUrl" to "https://example.invalid/$name")

    private suspend fun ApplicationTestBuilder.importFeed(account: Account, name: String): Long {
        assertEquals(1, request(HttpMethod.Post, "/api/rss/import", account, feed(name)).json()["count"].asInt)
        val response = request(HttpMethod.Get, "/api/rss", account)
        assertEquals(200, response.status.value)
        return JsonParser.parseString(response.bodyAsText()).asJsonArray.map { it.asJsonObject }
            .single { it["name"].asString == name }["id"].asLong
    }

    private suspend fun ApplicationTestBuilder.favorites(account: Account) =
        request(HttpMethod.Get, "/api/rss/favorites", account).let {
            assertEquals(200, it.status.value)
            JsonParser.parseString(it.bodyAsText()).asJsonArray
        }

    private suspend fun ApplicationTestBuilder.openShelf(key: String) = client.request("/openapi/v1/shelf") {
        header("X-API-Key", key)
    }

    private suspend fun ApplicationTestBuilder.request(method: HttpMethod, path: String, account: Account? = null, body: Any? = null) =
        client.request(path) {
            this.method = method
            account?.let { bearerAuth(it.token) }
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(GSON.toJson(body))
            }
        }

    private suspend fun HttpResponse.json() = bodyAsText().let { body ->
        assertEquals(200, status.value, body)
        JsonParser.parseString(body).asJsonObject
    }

    private suspend fun HttpResponse.assertOk() { assertTrue(json()["ok"].asBoolean) }

    private fun withApp(test: suspend ApplicationTestBuilder.() -> Unit) {
        val dir = Files.createTempDirectory("account-audit-").toFile()
        val challengeScope = ChallengeSolver.scope
        try {
            testApplication {
                environment { config = MapApplicationConfig("legado.dataDir" to dir.absolutePath) }
                application { module() }
                test()
            }
        } finally {
            ChallengeSolver.scope = challengeScope
            NetworkGuard.resetForTests()
            dir.deleteRecursively()
        }
    }
}
