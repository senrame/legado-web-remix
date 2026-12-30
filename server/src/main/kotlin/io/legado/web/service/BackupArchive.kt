package io.legado.web.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import io.legado.web.auth.TooManyRequestsException
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.LoggerFactory

internal class BackupArchive private constructor(val path: Path) : AutoCloseable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            retainForCleanup(e)
            return
        } catch (e: SecurityException) {
            retainForCleanup(e)
            return
        }
        closed = true
        pendingCleanup.remove(this)
        slots.release()
    }

    private fun retainForCleanup(error: Exception) {
        if (pendingCleanup.add(this)) {
            logger.warn("Could not remove temporary backup archive at {}; retaining its storage slot for retry", path, error)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(BackupArchive::class.java)
        private val slots = Semaphore(4)
        private val pendingCleanup = ConcurrentHashMap.newKeySet<BackupArchive>()

        fun create(): BackupArchive {
            pendingCleanup.forEach(BackupArchive::close)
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
