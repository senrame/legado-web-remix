package io.legado.web.service

import io.legado.web.auth.TooManyRequestsException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ImportQueue {
    private class Entry(val lock: Mutex = Mutex(), var jobs: Int = 0)
    private val users = mutableMapOf<Long, Entry>()

    suspend fun <T> run(userId: Long, action: suspend () -> T): T {
        val entry = synchronized(users) {
            val current = users.getOrPut(userId) { Entry() }
            if (current.jobs >= 3) throw TooManyRequestsException("导入或还原任务队列已满，请稍后重试")
            current.jobs++
            current
        }
        try {
            return entry.lock.withLock { action() }
        } finally {
            synchronized(users) {
                if (--entry.jobs == 0) users.remove(userId)
            }
        }
    }
}
