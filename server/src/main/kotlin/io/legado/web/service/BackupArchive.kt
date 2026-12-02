package io.legado.web.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import io.legado.web.auth.TooManyRequestsException
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.LoggerFactory

internal class BackupArchive private constructor(val path: Path) : AutoCloseable {
    override fun close() {
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            logger.warn("Could not remove temporary backup archive: {}", e.javaClass.simpleName)
            return
        }
        slots.release()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(BackupArchive::class.java)
        private val slots = Semaphore(4)

        fun create(): BackupArchive {
            if (!slots.tryAcquire()) throw TooManyRequestsException("备份临时存储繁忙，请稍后重试")
            return try {
                BackupArchive(Files.createTempFile("legado-restore-", ".zip"))
            } catch (e: Exception) {
                slots.release()
                throw e
            }
        }
    }
}

internal suspend fun <T> withBackupArchive(block: suspend (Path) -> T): T =
    BackupArchive.create().use { block(it.path) }
