package io.legado.web

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.help.engine.Engine
import io.legado.app.utils.GSON
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.AppSettings
import io.legado.web.config.DbSettings
import io.legado.web.db.BookSources
import io.legado.web.db.Books
import io.legado.web.db.Chapters
import io.legado.web.db.DatabaseFactory
import io.legado.web.db.DbEngineStore
import io.legado.web.db.Settings
import io.legado.web.db.Users
import io.legado.web.security.NetworkGuard
import io.legado.web.service.ProxyService
import io.legado.web.service.ReplaceRuleService
import io.legado.web.service.RssService
import io.legado.web.service.SettingService
import io.legado.web.service.ShelfService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProxyImageTest {

    private fun makeTwoStripePng(topColor: Color, bottomColor: Color, w: Int = 16, h: Int = 20): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.color = topColor
            g.fillRect(0, 0, w, h / 2)
            g.color = bottomColor
            g.fillRect(0, h / 2, w, h - h / 2)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun bitmapCompatEnforcesDimensionAndPixelLimits() {
        assertFailsWith<IllegalArgumentException> {
            Bitmap.createBitmap(Bitmap.MAX_DIMENSION + 1, 10, Bitmap.Config.ARGB_8888)
        }
        assertFailsWith<IllegalArgumentException> {
            Bitmap.createBitmap(10_000, 10_000, Bitmap.Config.ARGB_8888)
        }
        val small = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(small)
        canvas.drawColor(0xFF112233.toInt())
        val out = ByteArrayOutputStream()
        assertTrue(small.compress(Bitmap.CompressFormat.JPEG, 90, out))
        val decoded = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
        assertNotNull(decoded)
        assertEquals(8, decoded.width)
        assertEquals(8, decoded.height)
    }

    @Test
    fun proxyImageForwardsChapterRefererIsolatesUserCacheAndSupportsBitmapImageDecode() = runBlocking {
        NetworkGuard.configure { "127.0.0.1" }
        val tmpDir = Files.createTempDirectory("proxy-image-dir-").toFile().apply { deleteOnExit() }
        val dbFile = Files.createTempFile("proxy-image-test-", ".db").toFile().apply { deleteOnExit() }
        val dbSettings = DbSettings("sqlite", "jdbc:sqlite:${dbFile.absolutePath}", "", "", 1)
        DatabaseFactory.init(dbSettings)
        Engine.store = DbEngineStore()

        // Top half RED, bottom half BLUE — imageDecode will swap top and bottom halves!
        val scrambledPng = makeTwoStripePng(Color.RED, Color.BLUE)
        val hits = AtomicInteger(0)
        val lastReferer = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/img/cacheable.png") { ex ->
            hits.incrementAndGet()
            lastReferer.set(ex.requestHeaders.getFirst("Referer"))
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.responseHeaders.add("Cache-Control", "public, max-age=300")
            ex.sendResponseHeaders(200, scrambledPng.size.toLong())
            ex.responseBody.use { it.write(scrambledPng) }
        }
        server.createContext("/img/nostore.png") { ex ->
            hits.incrementAndGet()
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.responseHeaders.add("Cache-Control", "no-store")
            ex.sendResponseHeaders(200, scrambledPng.size.toLong())
            ex.responseBody.use { it.write(scrambledPng) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val (u1Id, u2Id) = transaction(DatabaseFactory.database) {
                Settings.insert {
                    it[Settings.key] = SettingService.ALLOW_USER_SOURCES
                    it[Settings.value] = "true"
                }
                val a = Users.insertAndGetId {
                    it[username] = "img-u1"
                    it[passwordHash] = "unused"
                    it[role] = "admin"
                    it[createdAt] = 0
                }.value
                val b = Users.insertAndGetId {
                    it[username] = "img-u2"
                    it[passwordHash] = "unused"
                    it[role] = "user"
                    it[createdAt] = 0
                }.value
                a to b
            }
            val u1 = UserPrincipal(u1Id, "img-u1", "admin")
            val u2 = UserPrincipal(u2Id, "img-u2", "user")

            val unscrambleJs = """
                var BitmapFactory = Packages.android.graphics.BitmapFactory;
                var Bitmap = Packages.android.graphics.Bitmap;
                var Canvas = Packages.android.graphics.Canvas;
                var Rect = Packages.android.graphics.Rect;
                var src = BitmapFactory.decodeByteArray(result, 0, result.length);
                var w = src.getWidth(), h = src.getHeight(), half = Math.floor(h / 2);
                var dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                var canvas = new Canvas(dst);
                canvas.drawBitmap(src, new Rect(0, half, w, h), new Rect(0, 0, w, half), null);
                canvas.drawBitmap(src, new Rect(0, 0, w, half), new Rect(0, half, w, h), null);
                var baos = new Packages.java.io.ByteArrayOutputStream();
                dst.compress(Bitmap.CompressFormat.PNG, 100, baos);
                baos.toByteArray();
            """.trimIndent()

            val bookSource = BookSource(
                bookSourceUrl = base,
                bookSourceName = "Comic Source",
                bookSourceType = 2,
                ruleContent = ContentRule(imageDecode = unscrambleJs),
            )
            val sourceId = transaction(DatabaseFactory.database) {
                BookSources.insertAndGetId {
                    it[ownerId] = u1.id
                    it[url] = bookSource.bookSourceUrl
                    it[name] = bookSource.bookSourceName
                    it[groupName] = ""
                    it[json] = GSON.toJson(bookSource)
                    it[isPublic] = true
                    it[createdAt] = 0
                }.value
            }
            val bookId1 = transaction(DatabaseFactory.database) {
                val id = Books.insertAndGetId {
                    it[userId] = u1.id
                    it[origin] = base
                    it[originName] = "Comic Source"
                    it[bookUrl] = "$base/book/1"
                    it[tocUrl] = "$base/book/1"
                    it[name] = "Comic 1"
                    it[author] = "Author"
                    it[type] = 64
                    it[inShelf] = true
                    it[createdAt] = 0
                }.value
                Chapters.insert {
                    it[Chapters.bookId] = id
                    it[Chapters.index] = 0
                    it[Chapters.title] = "Ch 1"
                    it[Chapters.url] = "$base/book/1/ch/0"
                }
                id
            }

            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val appSettings = AppSettings(tmpDir, dbSettings, "j", "e", "i", 1, emptyList(), true)
            val shelf = ShelfService(sources, ReplaceRuleService(), appSettings)
            val rss = RssService(sources, "proxy-rss-secret")
            val proxy = ProxyService(sources, shelf, maxCacheBytes = 1024 * 1024, rssService = rss)

            // 1. Fetch with chapterIndex=0: forwards chapter Referer and executes Bitmap/Canvas imageDecode
            val img1 = proxy.image(u1, "$base/img/cacheable.png", sourceId, base, bookId1, cover = false, chapterIndex = 0)
            assertEquals(1, hits.get())
            assertEquals("$base/book/1/ch/0", lastReferer.get())
            assertEquals("image/png", img1.contentType)
            val decoded1 = BitmapFactory.decodeByteArray(img1.bytes, 0, img1.bytes.size)
            assertNotNull(decoded1)
            // After swapping top (RED) and bottom (BLUE), top pixel must be BLUE and bottom pixel must be RED!
            assertEquals(Color.BLUE.rgb, decoded1.getPixel(4, 2))
            assertEquals(Color.RED.rgb, decoded1.getPixel(4, 15))

            // 2. Second request for u1 hits bounded LRU cache (no extra upstream hit)
            val img1Cached = proxy.image(u1, "$base/img/cacheable.png", sourceId, base, bookId1, cover = false, chapterIndex = 0)
            assertEquals(1, hits.get())
            assertEquals(img1.bytes.size, img1Cached.bytes.size)

            // 3. refresh=true bypasses cache and re-fetches upstream
            proxy.image(u1, "$base/img/cacheable.png", sourceId, base, bookId1, cover = false, chapterIndex = 0, refresh = true)
            assertEquals(2, hits.get())

            // 4. u2 does NOT share u1's cache entry (strict per-user isolation)
            proxy.image(u2, "$base/img/cacheable.png", sourceId, base, null, cover = false, chapterIndex = null)
            assertEquals(3, hits.get())

            // 5. Cache-Control: no-store is never cached
            proxy.image(u1, "$base/img/nostore.png", sourceId, base, bookId1, cover = false, chapterIndex = 0)
            proxy.image(u1, "$base/img/nostore.png", sourceId, base, bookId1, cover = false, chapterIndex = 0)
            assertEquals(5, hits.get())

            // 6. RSS source proxy inherits RssSource headers/Referer
            rss.import(u1, """{"sourceName":"ImgFeed","sourceUrl":"$base/feed","header":"{\"Referer\":\"$base/custom-ref\"}"}""")
            val rssId = rss.list(u1).single().id
            proxy.image(u1, "$base/img/cacheable.png", null, null, null, cover = true, rssSourceId = rssId)
            assertEquals("$base/custom-ref", lastReferer.get())
        } finally {
            server.stop(0)
            NetworkGuard.resetForTests()
        }
    }
}
