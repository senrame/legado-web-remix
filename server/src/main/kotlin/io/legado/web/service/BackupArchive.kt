package io.legado.web.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.slf4j.LoggerFactory

internal fun createBackupArchive(): Path = Files.createTempFile("legado-restore-", ".zip")

internal fun deleteBackupArchive(archive: Path) {
    try {
        Files.deleteIfExists(archive)
    } catch (e: IOException) {
        LoggerFactory.getLogger(BackupService::class.java).warn("Could not remove temporary backup archive: {}", e.javaClass.simpleName)
    }
}

internal suspend fun <T> withBackupArchive(block: suspend (Path) -> T): T {
    val archive = createBackupArchive()
    return try {
        block(archive)
    } finally {
        deleteBackupArchive(archive)
    }
}
