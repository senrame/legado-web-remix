package io.legado.web

import io.legado.app.data.entities.BookSource
import io.legado.app.help.CacheManager
import io.legado.app.help.engine.Engine
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.engine.SourcePageCookies
import io.legado.app.help.engine.cookieScope
import io.legado.app.help.http.CookieStore
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.db.DbEngineStore
import io.legado.web.db.Users
import io.legado.web.db.dbBlocking
import io.legado.web.service.BrowserBridge
import io.legado.web.service.SiteAccountService
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SiteAccountServiceTest {
    @Test
    fun clearAllRemovesOnlyCallersPersistentAndSessionCookies() = runBlocking {
        val file = Files.createTempFile("site-account-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val oldStore = Engine.store
        Engine.store = DbEngineStore()
        val account = "https://login.scoped.test/".toHttpUrl()
        val source = BookSource(bookSourceUrl = account.toString()).cookieScope()
        try {
            for (uid in listOf(1L, 2L)) {
                dbBlocking {
                    Users.insert {
                        it[username] = "fixture-$uid"
                        it[passwordHash] = "unused"
                        it[createdAt] = 0L
                    }
                }
                EngineContext.with(EngineContext(uid)) {
                    CookieStore.setCookie("https://example.com/", "sid=user$uid")
                    CacheManager.putMemory("example.com_session_cookie", "session=user$uid")
                }
                Engine.store.putCookie(uid, "webview|example.com", "browser=user$uid")
                Engine.store.putCookie(uid, "webview|other.org", "browser=other$uid")
                SourcePageCookies.save(uid, source, account, listOf(requireNotNull(Cookie.parse(account, "settings=saved"))), fromPage = true)
            }
            val service = SiteAccountService(BrowserBridge()) { _, _, _ -> }
            assertEquals(listOf("settings"), service.list(1).single { it.domain == "scoped.test" }.names)
            service.clear(1, "scoped.test")
            assertEquals(emptyList(), SourcePageCookies.matching(1, source, account))
            SourcePageCookies.save(1, source, account, listOf(requireNotNull(Cookie.parse(account, "settings=saved"))), fromPage = true)
            service.clearAll(1)
            assertEquals(emptyList(), service.list(1))
            assertEquals(listOf("example.com", "other.org", "scoped.test"), service.list(2).map { it.domain })
            EngineContext.with(EngineContext(1)) {
                assertEquals("", CookieStore.getCookie("https://example.com/"))
                assertNull(CacheManager.getFromMemory("example.com_session_cookie"))
            }
            EngineContext.with(EngineContext(2)) {
                assertEquals("sid=user2", CacheManager.getFromMemory("example.com_cookie"))
                assertEquals("session=user2", CacheManager.getFromMemory("example.com_session_cookie"))
            }
            assertEquals("browser=user2", Engine.store.getCookie(2, "webview|example.com"))
            dbBlocking { Users.deleteWhere { id eq 2L } }
            assertEquals(emptyList(), SourcePageCookies.matching(2, source, account))
        } finally { Engine.store = oldStore }
    }
}
