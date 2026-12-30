package io.legado.web

import io.legado.web.auth.TooManyRequestsException
import io.legado.web.service.BackupArchive
import io.legado.web.service.withBackupArchive
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupArchiveTest {
    @Test
    fun fourConcurrentArchivesReserveCapacityUntilTheirFilesAreRemoved() {
        val retained = mutableListOf<BackupArchive>()
        try {
            repeat(4) { retained.add(BackupArchive.create()) }
            assertFailsWith<TooManyRequestsException> { BackupArchive.create().close() }

            val released = retained.removeLast()
            repeat(2) { released.close() }
            assertFalse(Files.exists(released.path))
            BackupArchive.create().use {
                assertTrue(Files.exists(it.path))
                assertFailsWith<TooManyRequestsException> { BackupArchive.create().close() }
            }
        } finally {
            retained.forEach(BackupArchive::close)
        }
    }

    @Test
    fun failedTeardownKeepsItsSlotUntilDeletionCanBeRetried(): Unit = runBlocking {
        val retained = List(3) { BackupArchive.create() }
        var abandoned: Path? = null
        try {
            val failure = assertFailsWith<IllegalStateException> {
                withBackupArchive { path ->
                    abandoned = path
                    // A nonempty directory makes delete fail even for a privileged test runner.
                    Files.delete(path)
                    Files.createDirectory(path)
                    Files.writeString(path.resolve("fixture"), "local backup fixture")
                    error("restore stopped")
                }
            }
            assertEquals("restore stopped", failure.message)
            val path = requireNotNull(abandoned)
            assertFailsWith<TooManyRequestsException> { BackupArchive.create().close() }
            assertTrue(Files.exists(path.resolve("fixture")))

            Files.delete(path.resolve("fixture"))
            BackupArchive.create().use {
                assertFalse(Files.exists(path))
                assertFailsWith<TooManyRequestsException> { BackupArchive.create().close() }
            }
        } finally {
            abandoned?.let { path ->
                if (Files.isDirectory(path)) Files.deleteIfExists(path.resolve("fixture"))
                Files.deleteIfExists(path)
            }
            retained.forEach(BackupArchive::close)
        }
    }
}
