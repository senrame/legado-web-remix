package io.legado.web

import io.legado.web.auth.UserPrincipal
import io.legado.web.auth.TooManyRequestsException
import io.legado.web.config.AppSettings
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.*
import io.legado.web.service.ai.AiModelService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.*

class RssBackupTest {
    @Test
    fun rejectsExpandedByteLimitEvenWhenTheOversizedEntryIsNotRestored() = runBlocking {
        val fixture = Fixture()
        val user = UserPrincipal(31, "reader", "user")
        val source = """[{"sourceName":"Daily","sourceUrl":"https://example.org/feed"}]"""
        val archive = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("rssSources.json"))
                zip.write(source.encodeToByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("extra.bin"))
                val chunk = ByteArray(1024 * 1024)
                repeat(256) { zip.write(chunk) }
                zip.closeEntry()
            }
        }.toByteArray()

        val result = fixture.backup.import(user, archive, BackupService.Parts())

        assertFalse(result.committed)
        assertFalse(result.rolledBack)
        assertTrue(fixture.rss.list(user).isEmpty())
    }

    @Test
    fun rejectsArchiveWithTooManyIgnoredEntriesBeforeRestoringKnownFiles() = runBlocking {
        val fixture = Fixture()
        val user = UserPrincipal(31, "reader", "user")
        val entries = (1..1024).map { "extra/$it.txt" to "" } +
            ("rssSources.json" to """[{"sourceName":"Daily","sourceUrl":"https://example.org/feed"}]""")

        val result = fixture.backup.import(user, zip(*entries.toTypedArray()), BackupService.Parts())

        assertFalse(result.committed)
        assertFalse(result.rolledBack)
        assertTrue(fixture.rss.list(user).isEmpty())
    }

    @Test
    fun rssImportsWaitForSameUsersRestoreButNotForAnotherUsersRestore() = runBlocking {
        val fixture = Fixture()
        val owner = UserPrincipal(10, "owner", "admin")
        val reader = UserPrincipal(20, "reader", "user")
        val first = """{"sourceName":"Restored","sourceUrl":"https://example.org/feed"}"""
        val second = first.replace("Restored", "Imported")
        val third = first.replace("Restored", "Canceled")
        val canFinish = CompletableDeferred<Unit>()
        withTimeout(5000) {
            val restore = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.backup.import(owner, BackupService.Parts()) {
                    canFinish.await()
                    zip("rssSources.json" to "[$first]")
                }
            }
            val import = async(start = CoroutineStart.UNDISPATCHED) { fixture.rss.import(owner, second) }
            val canceled = async(start = CoroutineStart.UNDISPATCHED) { fixture.rss.import(owner, third) }
            assertFailsWith<TooManyRequestsException> { fixture.rss.import(owner, first) }
            canceled.cancelAndJoin()
            assertEquals(1, fixture.rss.import(reader, second))
            assertTrue(fixture.rss.list(owner).isEmpty())
            canFinish.complete(Unit)
            val summary = restore.await()
            assertTrue(summary.committed, summary.failures.toString())
            assertEquals(1, import.await())
            assertEquals("Imported", fixture.rss.list(owner).single().name)
        }
    }

    @Test
    fun restoresOwnedSourceAndPrivateArticleStateUnderNewIdsWithoutPublishing() = runBlocking {
        val fixture = Fixture()
        val origin = UserPrincipal(10, "origin", "admin")
        val destination = UserPrincipal(20, "destination", "user")
        fixture.rss.import(origin, """{"sourceName":"Daily","sourceUrl":"https://example.org/feed"}""")
        val id = fixture.rss.list(origin).single().id
        val config = assertNotNull(fixture.rss.edit(origin, id).config)
        fixture.rss.save(origin, id, config, true)
        val article = RssArticle("a".repeat(64), "Story", "https://example.org/story", "", "<p>Story</p>", null, access = "old-signature")
        fixture.rss.updateState(origin, id, RssUpdate(article, read = true, starred = true))

        val bytes = fixture.backup.export(origin, BackupService.Parts())
        val files = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        assertContains(files.keys, "rssSources.json")
        assertContains(files.getValue("rssStar.json"), "https://example.org/story")
        assertFalse(files.values.any { "old-signature" in it })
        repeat(2) { assertTrue(fixture.backup.import(destination, bytes, BackupService.Parts()).committed) }
        val restored = fixture.rss.list(destination).single { it.editable }
        assertFalse(restored.shared)
        assertNotEquals(id, restored.id)
        assertEquals(article.copy(read = true, starred = true, access = null), fixture.rss.favorites(destination).single().article)
        assertEquals(id, fixture.rss.favorites(origin).single().sourceId)
    }

    @Test
    fun restoresReadingAppSourcesAndStarsAndRejectsMalformedArchivesBeforeWriting() = runBlocking {
        val fixture = Fixture()
        val user = UserPrincipal(30, "reader", "user")
        val source = """[{"sourceName":"Daily","sourceUrl":"https://example.org/feed"}]"""
        val star = """[{"origin":"https://example.org/feed","link":"https://example.org/story","title":"Story","content":"<p>Story</p><script>no()</script>"}]"""
        val rejected = fixture.backup.import(user, zip("rssSources.json" to source, "rssStar.json" to "[{}]"), BackupService.Parts())
        assertFalse(rejected.committed)
        assertFalse(rejected.rolledBack)
        assertTrue(fixture.rss.list(user).isEmpty())

        val result = fixture.backup.import(user, zip("rssSources.json" to source, "rssStar.json" to star), BackupService.Parts())
        assertTrue(result.committed, result.failures.toString())
        assertEquals("Daily", fixture.rss.list(user).single().name)
        assertEquals("<p>Story</p>", fixture.rss.favorites(user).single().article.html)
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private class Fixture {
        val rss: RssService
        val backup: BackupService

        init {
            val dir = Files.createTempDirectory("rss-backup-").toFile().apply { deleteOnExit() }
            val db = DbSettings("sqlite", "jdbc:sqlite:${dir.absolutePath}/test.db", "", "", 1)
            DatabaseFactory.init(db)
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val replace = ReplaceRuleService()
            val shelf = ShelfService(sources, replace, AppSettings(dir, db, "j", "e", "i", 1, emptyList(), true))
            rss = RssService(sources, "rss-backup-test")
            backup = BackupService(sources, shelf, replace, DictRuleService(sources), TxtTocRuleService(sources), TtsService(sources), AiModelService(), rss)
        }
    }
}
