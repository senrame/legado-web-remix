package io.legado.web.webview

import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BrowserConnection(private val address: () -> String?, private val contexts: BrowserContexts) : AutoCloseable {
    private val lock = Mutex()
    private val state = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var active = 0
    private var connection: CdpWebViewProvider.CdpConnection? = null
    private var connectedTo: String? = null
    private var idleJob: Job? = null
    private var closed = false

    internal suspend fun acquire(): Pair<CdpWebViewProvider.CdpConnection, String> = lock.withLock {
        val addr = address() ?: throw io.legado.app.exception.NoStackTraceException("没有设置浏览器")
        val stale = synchronized(state) {
            check(!closed) { "浏览器连接已关闭" }
            val existing = connection
            if (existing?.isOpen == true && connectedTo == addr) {
                idleJob?.cancel()
                active++
                return existing to addr
            }
            connection = null
            connectedTo = null
            existing
        }
        stale?.close()
        val (url, host) = withContext(Dispatchers.IO) { RemoteCdp.resolve(addr) }
        val created = synchronized(state) {
            check(!closed) { "浏览器连接已关闭" }
            CdpWebViewProvider.CdpConnection(url, host).also { connection = it }
        }
        try {
            created.awaitOpen()
            contexts.cleanup(addr, created)
            created.send("Target.setDiscoverTargets", JsonObject().apply { addProperty("discover", true) })
            synchronized(state) {
                check(!closed && created.isOpen) { "浏览器连接已关闭" }
                idleJob?.cancel()
                connectedTo = addr
                active++
            }
            created to addr
        } catch (cause: Throwable) {
            synchronized(state) { if (connection === created) connection = null }
            created.close()
            throw cause
        }
    }

    fun checkReachable(): String? = try {
        val addr = address() ?: throw io.legado.app.exception.NoStackTraceException("没有设置浏览器")
        val ready = synchronized(state) {
            check(!closed) { "浏览器连接已关闭" }
            connection?.isOpen == true && connectedTo == addr
        }
        if (!ready) RemoteCdp.ping(addr)
        null
    } catch (cause: Exception) { cause.message ?: cause.javaClass.simpleName }

    fun release(): Unit = synchronized(state) {
        if (--active != 0 || closed) return
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(5 * 60_000L)
            val idle = lock.withLock {
                synchronized(state) {
                    if (active != 0) null
                    else connection.also {
                        connection = null
                        connectedTo = null
                    }
                }
            }
            idle?.close()
        }
    }

    override fun close() {
        val current = synchronized(state) {
            closed = true
            connection.also {
                connection = null
                connectedTo = null
            }
        }
        scope.coroutineContext[Job]?.cancel()
        current?.close()
    }
}
