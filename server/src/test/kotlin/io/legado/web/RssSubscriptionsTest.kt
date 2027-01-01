package io.legado.web

import com.google.gson.JsonParser
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.RssService
import io.legado.web.service.SourceConfigService
import io.legado.web.service.RssUpdate
import io.legado.web.service.RssVideo
import io.legado.web.service.RssMediaSession
import io.legado.web.service.RssMediaTicket
import io.legado.web.service.RssVideoSelection
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import io.legado.web.service.parseStandardRss
import io.legado.web.service.cleanRssArticleHtml
import io.legado.web.service.extractRssAudios
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.jsoup.Jsoup

class RssSubscriptionsTest {
    @Test
    fun scriptPlayerBodyDropsOldControlsButKeepsTheArticle() {
        val base = "https://example.org/show/"
        val controls = """<div><video></video><button>播放</button></div>
            <div><button>下一集</button><select><option>第一集</option></select></div>
            <section><span>线路（点一条切换）</span><div id="choices"></div></section>
            <div><span>倍速</span><div id="rates"></div></div>
            <div><span>选集</span><div id="episodes"><a data-ep="1">第 1 集</a></div></div>
            <div id="ex">退出横屏</div><div class="ctl"><span id="tm">0:00 / 0:00</span></div>
            <div id="st">正在加载选集…</div><label><input type="checkbox" id="auto"> 连续播放</label>
            <div><span>播放路线（点一条切换）</span><div id="routes"></div></div>
            <div><span>季数切换</span><div id="seasons"></div></div>"""
        val intro = """<article><h2>剧集简介</h2><p>在两条线路间穿行。<a href="cast">演职员</a></p><img src="poster.jpg"></article>"""
        val page = """<!doctype html><html><head><title>原播放器标题</title></head>
            <body>$controls$intro<script>init()</script></body></html>"""
        val body = Jsoup.parseBodyFragment(cleanRssArticleHtml(page, base, true).orEmpty())
        assertEquals("剧集简介 在两条线路间穿行。演职员", body.text())
        assertEquals("https://example.org/show/cast", body.selectFirst("a")?.attr("href"))
        assertEquals("https://example.org/show/poster.jpg", body.selectFirst("img")?.attr("src"))
        assertEquals(null, cleanRssArticleHtml(controls, base, true))
        assertContains(cleanRssArticleHtml("<p>选集</p>", base, false).orEmpty(), "选集")
    }

    @Test
    fun onlyTakesMediaAddressesDeclaredByVideoElements() {
        val base = "https://example.org/article"
        val html = Jsoup.parseBodyFragment("""<a href="/unrelated.m3u8">Link</a>
            <script>const src = '/hidden.m3u8'</script>
            <video onclick="play()"><source src="/episode.m3u8"><source src="/fallback.mp4"></video>
            <video src="/other.mp4"></video><video src="javascript:bad()"></video>""")
        assertEquals(listOf("https://example.org/episode.m3u8", "https://example.org/other.mp4"),
            RssVideo.embeddedTargets(html, base).map { it.toString() })
    }

    @Test
    fun mediaRuleResolvesRelativeHlsAndPreservesEpisodeOrder() {
        val page = "https://example.org/shows/article"
        val detail = """<main>
            <a class="episode" href="../streams/z.m3u8?quality=hd">First</a>
            <a class="episode" href="javascript:bad()">Not media</a>
            <a class="episode" href="">Empty</a>
            <a class="episode" href="../streams/z.m3u8?quality=hd#duplicate">Duplicate</a>
            <a class="episode" href="http://example.org/unsafe.m3u8">Insecure</a>
            <a class="episode" href="https://media.example.org/a.m3u8">Second</a>
            <a href="/other.m3u8">Not an episode</a></main>"""
        val rule = AnalyzeRule().setContent(detail, page)
        assertEquals(listOf("https://example.org/streams/z.m3u8?quality=hd", "https://media.example.org/a.m3u8"),
            RssVideo.targets(rule, "@css:a.episode@href", page).map { it.toString() })
    }

    @Test
    fun rejectsUnsignedPlaybackAndUnpublishedSourcesBeforeResolvingMedia() = runBlocking {
        val file = Files.createTempFile("rss-video-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val settings = SettingService()
        val rss = RssService(SourceService(settings, UserService(settings)), "rss-video-test")
        val admin = UserPrincipal(1, "admin", "admin")
        val reader = UserPrincipal(2, "reader", "user")
        rss.import(admin, """{"sourceName":"Test video","sourceUrl":"https://example.org/feed","ruleVideo":"@css:a.episode@href"}""")
        val id = rss.list(admin).single().id
        val selection = RssVideoSelection("https://example.org/video/123/", "invalid-proof", 2)
        val session = RssMediaSession(0, Long.MAX_VALUE)
        for (direct in listOf(false, true)) {
            val request = selection.copy(direct = direct)
            assertFailsWith<NotFoundException> { rss.video(reader, id, request, session) }
            assertFailsWith<BadRequestException> { rss.video(admin, id, request.copy(episode = 501), session) }
            assertFailsWith<BadRequestException> { rss.video(admin, id, request.copy(route = 51), session) }
            assertFailsWith<BadRequestException> { rss.video(admin, id, request.copy(season = 0), session) }
            assertFailsWith<ForbiddenException> { rss.video(admin, id, request, session) }
        }
        assertFailsWith<ForbiddenException> {
            val ticket = RssMediaTicket(admin.id, session.version, session.expiresAt, "https://example.org/video.m3u8", "invalid-proof")
            rss.openMedia(id, ticket, null, UserService(settings))
        }
        Unit
    }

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
        val result = rss.refreshSubscription(admin) { "[${public.replace("Public", "Remote public")},${private.replace("Private", "Updated").replace("false", "true")}]" }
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

    @Test
    fun extractsRssAudioTracksAndEnforcesSignedAudioTickets() = runBlocking {
        val base = "https://podcast.example.org/episodes/1"
        val entries = parseStandardRss("""<rss version="2.0"><channel><item>
          <title>Ep 1</title><link>/ep/1</link><guid>ep1</guid>
          <enclosure url="https://cdn.example.org/ep1.mp3" type="audio/mpeg" length="1024"/>
          <description><![CDATA[<p>Show notes</p>]]></description>
          </item></channel></rss>""", base)
        assertEquals("https://cdn.example.org/ep1.mp3", entries.single().audio)

        val html = """<audio title="Intro" src="/media/intro.mp3"></audio>
            <audio><source src="https://cdn.example.org/main.m4a" title="Main"></audio>
            <a href="http://insecure.example.org/no.mp3">Insecure</a>
            <a href="https://cdn.example.org/bonus.flac">Bonus Track</a>"""
        val tracks = extractRssAudios(html, base)
        assertEquals(
            listOf(
                "Intro" to "https://podcast.example.org/media/intro.mp3",
                "Main" to "https://cdn.example.org/main.m4a",
                "Bonus Track" to "https://cdn.example.org/bonus.flac",
            ),
            tracks,
        )

        val file = Files.createTempFile("rss-audio-ticket-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${file.absolutePath}", "", "", 1))
        val settings = SettingService()
        val rss = RssService(SourceService(settings, UserService(settings)), "rss-audio-secret")
        val admin = UserPrincipal(1, "admin", "admin")
        rss.import(admin, """{"sourceName":"Pod","sourceUrl":"https://podcast.example.org/feed"}""")
        val id = rss.list(admin).single().id
        val session = RssMediaSession(0, Long.MAX_VALUE)
        assertFailsWith<ForbiddenException> {
            rss.audioTicket(admin, id, "https://cdn.example.org/ep1.mp3", "bad-sig", "Ep 1", session)
        }
        Unit
    }
}
