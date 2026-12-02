package io.legado.web

import io.legado.web.auth.TooManyRequestsException
import io.legado.web.service.BackupArchive
import java.nio.file.Files
import kotlin.test.Test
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
            released.close()
            assertFalse(Files.exists(released.path))
            BackupArchive.create().use { assertTrue(Files.exists(it.path)) }
        } finally {
            retained.forEach(BackupArchive::close)
        }
    }
}
