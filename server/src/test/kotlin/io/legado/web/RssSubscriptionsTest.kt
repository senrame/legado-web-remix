package io.legado.web

import com.google.gson.JsonParser
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.RssService
import io.legado.web.service.SourceConfigService
import io.legado.web.service.RssUpdate
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import io.legado.web.service.parseStandardRss
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class RssSubscriptionsTest {
    @Test
    fun parsesRssAndAtomAndCleansEmbeddedMarkup() {
        val base = "https://news.example.org/feeds/main.xml"
        val entries = parseStandardRss("""<rss version="2.0"><channel><item>
          <title>One &amp; two</title><link>../news</link><guid>1</guid>
          <description><![CDATA[<p>Story<img src="../image.jpg" onerror="bad()"></p><script>bad()</script>]]></description>
          </item></channel></rss>""", base)
        val article = entries.single()
        assertEquals("One & two", article.title)
        assertEquals("https://news.example.org/news", article.link)
        assertContains(article.html, "https://news.example.org/image.jpg")
        assertFalse("onerror" in article.html || "<script" in article.html)

        val atom = parseStandardRss("""<feed xmlns="http://www.w3.org/2005/Atom"><entry>
          <title>Daily</title><id>item:2</id><link rel="self" href="/feed"/><link href="/article"/>
          <updated>2026-11-30</updated><content type="html">&lt;p&gt;hello&lt;/p&gt;</content>
          </entry></feed>""", base).single()
        assertEquals("https://news.example.org/article", atom.link)
        assertEquals("2026-11-30", atom.date)
        assertContains(atom.html, "<p>hello</p>")
    }

    @Test
    fun subscriptionsAndArticleStateRespectVisibilityAndOwnership() = runBlocking {
        val file = Files.createTempFile("rss-test-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val settings = SettingService()
        val service = RssService(SourceService(settings, UserService(settings)), "rss-test-secret")
        val admin = UserPrincipal(1, "admin", "admin")
        val reader = UserPrincipal(2, "reader", "user")
        val third = UserPrincipal(3, "third", "user")
        val json = """{"sourceName":"Reader feed","sourceUrl":"https://news.example.org/feed"}"""
        service.import(reader, json)
        val personal = service.list(reader).single().id
        assertEquals(emptyList(), service.list(admin))
        assertFailsWith<NotFoundException> { service.edit(admin, personal) }
        assertFailsWith<ForbiddenException> { service.save(reader, personal, JsonParser.parseString(json).asJsonObject, true) }
        assertFailsWith<ForbiddenException> {
            service.import(reader, """{"sourceName":"Rule","sourceUrl":"https://news.example.org/feed","ruleArticles":"@js:[]"}""")
        }

        val tool = """{"sourceName":"Tool","sourceUrl":"https://news.example.org/tool","singleUrl":true,
            "startHtml":"<a href='legado://import/bookSource?src=https%3A%2F%2Fexample.org%2Frules'>Import</a>","enableJs":true}"""
        service.save(admin, null, JsonParser.parseString(tool).asJsonObject, true)
        val shared = service.list(third).single().id
        assertFailsWith<NotFoundException> { service.edit(third, shared) }
        assertContains(service.single(third, shared, 0).html.orEmpty(), "legado://import/bookSource")
        assertEquals(true, service.export(admin).single().get("enableJs").asBoolean)
        val article = parseStandardRss("<rss><channel><item><title>Story</title></item></channel></rss>", "https://news.example.org").single()
        service.updateState(reader, shared, RssUpdate(article, read = true, starred = true))
        assertEquals("Story", service.favorites(reader).single().article.title)
        assertEquals(emptyList(), service.favorites(third))
        service.remove(admin, shared)
        assertEquals(emptyList(), service.favorites(reader))
    }

    @Test
    fun linkedRefreshPreservesPublicRulesDisabledStateAndFavorites() = runBlocking {
        val file = Files.createTempFile("rss-refresh-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val settings = SettingService()
        val rss = RssService(SourceService(settings, UserService(settings)), "rss-refresh-test")
        val admin = UserPrincipal(1, "admin", "admin")
        val reader = UserPrincipal(2, "reader", "user")
        val public = """{"sourceName":"Public","sourceUrl":"https://example.org/public"}"""
        val private = """{"sourceName":"Private","sourceUrl":"https://example.org/private","enabled":false}"""
        rss.save(admin, null, JsonParser.parseString(public).asJsonObject, true)
        rss.import(admin, private)
        val id = rss.list(admin).single { !it.shared }.id
        val article = parseStandardRss("<rss><channel><item><title>Story</title></item></channel></rss>", "https://example.org").single()
        rss.updateState(admin, id, RssUpdate(article, read = true, starred = true))
        val result = rss.refreshSubscription(admin, "[${public.replace("Public", "Remote public")},${private.replace("Private", "Updated").replace("false", "true")}]")
        assertEquals(0, result.added)
        assertEquals(1, result.updated)
        assertEquals("Public", rss.list(reader).single().name)
        assertEquals("Updated", rss.list(admin).single { it.id == id }.name)
        assertFalse(rss.list(admin).single { it.id == id }.enabled)
        assertEquals(id, rss.favorites(admin).single().sourceId)
    }

    @Test
    fun publicFeedLoginInformationUsesBothAccountAndSourceIdentity() = runBlocking {
        val file = Files.createTempFile("rss-login-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val settings = SettingService()
        val sources = SourceService(settings, UserService(settings))
        val rss = RssService(sources, "rss-login-test")
        val login = SourceConfigService(sources)
        val publisher = UserPrincipal(1, "publisher", "admin")
        val reader = UserPrincipal(2, "reader", "admin")
        val form = """[{"name":"account","type":"text"}]"""
        val config = JsonParser.parseString("""{"sourceName":"Feed","sourceUrl":"https://example.org/feed"}""").asJsonObject
        config.addProperty("loginUi", form)
        rss.save(publisher, null, config.deepCopy(), true)
        rss.save(reader, null, config.deepCopy(), false)
        val shared = rss.list(reader).single { it.shared }.id
        val own = rss.list(reader).single { it.editable }.id
        val source = rss.loginSource(reader, shared)
        login.saveLoginInfo(reader, source, mapOf("account" to "reader-value"))
        assertEquals("account", login.loginConfig(reader, shared, source).loginUi.single().name)
        assertEquals(mapOf("account" to "reader-value"), login.loginConfig(reader, shared, source).loginInfo)
        assertEquals("", login.loginConfig(reader, own, rss.loginSource(reader, own)).loginInfo["account"].orEmpty())
        assertEquals("", login.loginConfig(publisher, shared, rss.loginSource(publisher, shared)).loginInfo["account"].orEmpty())
    }
}
