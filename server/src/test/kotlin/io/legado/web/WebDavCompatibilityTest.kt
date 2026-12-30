package io.legado.web

import com.sun.net.httpserver.HttpServer
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.AppSettings
import io.legado.web.config.DbSettings
import io.legado.web.db.Books
import io.legado.web.db.DatabaseFactory
import io.legado.web.db.Users
import io.legado.web.db.dbQuery
import io.legado.web.service.BackupService
import io.legado.web.service.DictRuleService
import io.legado.web.service.ReplaceRuleService
import io.legado.web.service.RssService
import io.legado.web.service.SettingService
import io.legado.web.service.ShelfService
import io.legado.web.service.SourceService
import io.legado.web.service.TtsService
import io.legado.web.service.TxtTocRuleService
import io.legado.web.service.UserService
import io.legado.web.service.WebDavService
import io.legado.web.service.ai.AiModelService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class WebDavCompatibilityTest {
    @Test
    fun configuredDirectoryPreservesPathEscapesAndUrlComponents() = fixture { dav, server, user, book ->
        dav.save(user, config("${server.url}/dav%20base%2Fteam?ticket=a%2Bb&mode=dav#settings", "pre%20encoded/本地 A+B#?"))
        val base = "/dav%20base%2Fteam/"
        val root = base + "pre%20encoded/%E6%9C%AC%E5%9C%B0%20A%2BB%23%3F/"
        val progress = root + "bookProgress/"
        val file = progress + "A%2BB%20%23story__Writer.json"
        dav.uploadProgress(user, book)
        assertEquals(WebDavService.RemoteProgress(4, 0, "chapter", 123), dav.pullProgress(user, book))
        assertEquals(listOf("PROPFIND" to base, "MKCOL" to root, "MKCOL" to root, "MKCOL" to progress,
            "PUT" to file, "GET" to file), server.requests.map { it.method to it.path })
        assertEquals(setOf("ticket=a%2Bb&mode=dav"), server.requests.map { it.query }.toSet())
    }

    @Test
    fun progressAtDavRootCreatesOnlyProgressCollection() = fixture { dav, server, user, book ->
        dav.save(user, config(server.url, ""))
        dav.uploadProgress(user, book)
        assertNotNull(dav.pullProgress(user, book))
        assertEquals(listOf("/bookProgress/"), server.requests.filter { it.method == "MKCOL" }.map { it.path })
    }

    @Test
    fun appBackupNamesRoundTripThroughListingAndDownload() = fixture { dav, server, user, _ ->
        dav.save(user, config("${server.url}/dav/", ""))
        val ordinary = dav.backup(user)
        val archive = assertNotNull(server.files["/dav/${ordinary.name}"])
        val special = "backup2026-12-08-A+B #notes?.zip"
        val encoded = "backup2026-12-08-A%2BB%20%23notes%3F.zip"
        server.files["/dav/$encoded"] = archive
        server.hrefs = listOf("/dav/", "${server.url}/dav/${ordinary.name}", "backup2026-12-08-A+B%20%23notes%3F.zip")

        assertEquals(setOf(ordinary.name, special), dav.list(user).map { it.name }.toSet())
        assertEquals(dav.preview(user, ordinary.name), dav.preview(user, special))
        assertEquals(listOf("/dav/${ordinary.name}", "/dav/$encoded"), server.requests.filter { it.method == "GET" }.map { it.path })
    }

    @Test
    fun generatedBackupUploadsAndDownloadsTheSameFile() = fixture { dav, server, user, _ ->
        dav.save(user, config("${server.url}/dav/", "legado").copy(deviceName = "Reader+#%20"))
        val result = dav.backup(user)
        val path = "/dav/legado/" + result.name.replace("+#%20", "%2B%23%2520")
        assertEquals(result.size, assertNotNull(server.files[path], "Uploaded path was ${server.files.keys}").size)
        server.hrefs = listOf(path)
        assertEquals(result.name, dav.list(user).single().name)
        dav.preview(user, result.name)
        assertEquals(path, server.requests.last().path)
    }

    private fun config(url: String, dir: String) = WebDavService.ConfigInput(
        url = url, account = "fixture", password = "fixture-password", dir = dir, syncProgress = true,
    )

    private fun fixture(test: suspend (WebDavService, DavServer, UserPrincipal, Long) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("webdav-compat-").toFile()
        try {
            DavServer().use { server ->
                val db = DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1)
                DatabaseFactory.init(db)
                val settings = SettingService()
                val users = UserService(settings)
                val sources = SourceService(settings, users)
                val rules = ReplaceRuleService()
                val shelf = ShelfService(sources, rules, AppSettings(dir, db, "j", "e", "i", 1, emptyList(), true))
                val backup = BackupService(sources, shelf, rules, DictRuleService(sources), TxtTocRuleService(sources),
                    TtsService(sources), AiModelService(), RssService(sources, "test"))
                val (userId, book) = dbQuery {
                    val uid = Users.insertAndGetId {
                        it[username] = "admin"
                        it[passwordHash] = "unused"
                        it[createdAt] = 0
                    }.value
                    uid to Books.insertAndGetId {
                        it[userId] = uid
                        it[bookUrl] = "fixture-book"
                        it[origin] = "fixture-source"
                        it[name] = "A+B #story?"
                        it[author] = "Writer"
                        it[createdAt] = 0
                        it[durChapterIndex] = 4
                        it[durChapterTime] = 123
                        it[durChapterTitle] = "chapter"
                    }.value
                }
                test(WebDavService(backup, users, CoroutineScope(coroutineContext)), server, UserPrincipal(userId, "admin", "admin"), book)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private class DavServer : AutoCloseable {
        data class DavRequest(val method: String, val path: String, val query: String?)

        val requests = ConcurrentLinkedQueue<DavRequest>()
        val files = ConcurrentHashMap<String, ByteArray>()
        @Volatile var hrefs = emptyList<String>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val method = it.requestMethod
                    val path = it.requestURI.rawPath
                    requests += DavRequest(method, path, it.requestURI.rawQuery)
                    val input = it.requestBody.readBytes()
                    when (method) {
                        "PROPFIND" -> {
                            val children = if (it.requestHeaders.getFirst("Depth") == "1") hrefs else emptyList()
                            val xml = children.joinToString("", "<multistatus xmlns=\"DAV:\">", "</multistatus>") { href ->
                                "<response><href>$href</href><propstat><prop/></propstat></response>"
                            }.toByteArray()
                            it.sendResponseHeaders(207, xml.size.toLong())
                            it.responseBody.write(xml)
                        }
                        "MKCOL" -> it.sendResponseHeaders(if (path == "/") 403 else 201, -1)
                        "PUT" -> {
                            files[path] = input
                            it.sendResponseHeaders(201, -1)
                        }
                        "GET" -> {
                            val bytes = files[path]
                            if (bytes == null) it.sendResponseHeaders(404, -1)
                            else {
                                it.sendResponseHeaders(200, bytes.size.toLong())
                                it.responseBody.write(bytes)
                            }
                        }
                        else -> it.sendResponseHeaders(405, -1)
                    }
                }
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}"

        override fun close() = server.stop(0)
    }
}
