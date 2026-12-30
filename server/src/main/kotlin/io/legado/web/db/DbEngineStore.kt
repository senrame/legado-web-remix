package io.legado.web.db

import io.legado.app.help.engine.EngineStore
import io.legado.app.help.engine.SourceCookieScope
import io.legado.app.utils.GSON
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于数据库的引擎存储，带进程内缓存（书源脚本会高频读写变量）
 */
class DbEngineStore(private val database: Database = DatabaseFactory.database) : EngineStore {

    private fun <T> dbBlocking(block: JdbcTransaction.() -> T): T = transaction(database) { block() }

    private data class Entry(val value: String?, val deadline: Long)

    private val cache: MutableMap<String, Entry> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Entry>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > 5000
        }
    )
    private val cookies = ConcurrentHashMap<String, String>()

    private fun k(userId: Long, key: String) = "$userId|$key"

    override fun getCache(userId: Long, key: String): String? {
        val entry = cache[k(userId, key)] ?: run {
            dbBlocking {
                EngineCaches.selectAll()
                    .where { (EngineCaches.userId eq userId) and (EngineCaches.key eq key) }
                    .firstOrNull()
                    ?.let { Entry(it[EngineCaches.value], it[EngineCaches.deadline]) }
            } ?: Entry(null, 0)
        }.also {
            if ((it.value?.length ?: 0) <= 65536) cache[k(userId, key)] = it
        }
        if (entry.value == null) return null
        if (entry.deadline != 0L && entry.deadline < System.currentTimeMillis()) {
            deleteCache(userId, key)
            return null
        }
        return entry.value
    }

    override fun putCache(userId: Long, key: String, value: String, deadline: Long) {
        require(key.length <= 512) { "缓存 key 过长" }
        if (value.length <= 65536) cache[k(userId, key)] = Entry(value, deadline) else cache.remove(k(userId, key))
        dbBlocking {
            EngineCaches.upsert {
                it[EngineCaches.userId] = userId
                it[EngineCaches.key] = key
                it[EngineCaches.value] = value
                it[EngineCaches.deadline] = deadline
            }
        }
    }

    override fun deleteCache(userId: Long, key: String) {
        cache[k(userId, key)] = Entry(null, 0)
        dbBlocking {
            EngineCaches.deleteWhere { (EngineCaches.userId eq userId) and (EngineCaches.key eq key) }
        }
    }

    override fun listCacheByPrefix(userId: Long, prefix: String, limit: Int): Map<String, String> {
        if (prefix.isEmpty() || limit <= 0) return emptyMap()
        val lastChar = prefix.last()
        val upper = if (lastChar < Char.MAX_VALUE) prefix.dropLast(1) + (lastChar + 1) else null
        val now = System.currentTimeMillis()
        return dbBlocking {
            val query = if (upper != null) {
                EngineCaches.selectAll().where {
                    (EngineCaches.userId eq userId) and
                        (EngineCaches.key greaterEq prefix) and
                        (EngineCaches.key less upper)
                }
            } else {
                EngineCaches.selectAll().where {
                    (EngineCaches.userId eq userId) and (EngineCaches.key greaterEq prefix)
                }
            }
            val out = LinkedHashMap<String, String>()
            for (row in query.limit(limit * 2)) {
                val key = row[EngineCaches.key]
                if (!key.startsWith(prefix)) continue
                val deadline = row[EngineCaches.deadline]
                if (deadline != 0L && deadline < now) continue
                out[key.removePrefix(prefix)] = row[EngineCaches.value]
                if (out.size >= limit) break
            }
            out
        }
    }

    override fun getCookie(userId: Long, domain: String): String? {
        val kk = k(userId, domain)
        cookies[kk]?.let { return it.ifEmpty { null } }
        val v = dbBlocking {
            Cookies.selectAll()
                .where { (Cookies.userId eq userId) and (Cookies.domain eq domain) }
                .firstOrNull()?.get(Cookies.cookie)
        }
        cookies[kk] = v ?: ""
        return v
    }

    override fun putCookie(userId: Long, domain: String, cookie: String) {
        cookies[k(userId, domain)] = cookie
        dbBlocking {
            Cookies.upsert {
                it[Cookies.userId] = userId
                it[Cookies.domain] = domain
                it[Cookies.cookie] = cookie
            }
        }
    }

    override fun deleteCookie(userId: Long, domain: String) {
        cookies[k(userId, domain)] = ""
        dbBlocking {
            Cookies.deleteWhere { (Cookies.userId eq userId) and (Cookies.domain eq domain) }
        }
    }

    private fun pageBucket(userId: Long, source: SourceCookieScope, url: HttpUrl) =
        (SourcePageCookieJars.userId eq userId) and (SourcePageCookieJars.sourceKey eq source.storageKey) and
            (SourcePageCookieJars.host eq url.host)

    override fun getSourcePageCookies(userId: Long, source: SourceCookieScope, url: HttpUrl): List<Cookie> = dbBlocking {
        SourcePageCookieJars.selectAll().where { pageBucket(userId, source, url) }.firstOrNull()
            ?.let { decodePageCookies(url, it[SourcePageCookieJars.cookies]) }.orEmpty()
    }

    override fun updateSourcePageCookies(userId: Long, source: SourceCookieScope, url: HttpUrl, update: (List<Cookie>) -> List<Cookie>) {
        val bucket = pageBucket(userId, source, url)
        dbBlocking {
            // Claim the row without replacing its payload, including on the first write to a bucket.
            SourcePageCookieJars.upsert(onUpdateExclude = listOf(SourcePageCookieJars.cookies, SourcePageCookieJars.lastExpiry)) {
                it[SourcePageCookieJars.userId] = userId
                it[sourceKey] = source.storageKey
                it[host] = url.host
                it[site] = url.topPrivateDomain() ?: url.host
                it[bookSourceId] = source.bookSourceId
                it[rssSourceId] = source.rssSourceId
                it[cookies] = "[]"
                it[lastExpiry] = 0
            }
            val previous = SourcePageCookieJars.selectAll().where { bucket }.single()[SourcePageCookieJars.cookies]
            val existing = decodePageCookies(url, previous)
            val next = update(existing)
            if (next.isEmpty()) {
                SourcePageCookieJars.deleteWhere { bucket }
            } else if (next != existing) {
                SourcePageCookieJars.update({ bucket }) {
                    it[cookies] = GSON.toJson(next.map { cookie -> StoredPageCookie(cookie.toString(), cookie.expiresAt) })
                    it[lastExpiry] = next.maxOf { cookie -> cookie.expiresAt }
                }
            }
        }
    }

    override fun deleteSourcePageCookies(userId: Long, source: SourceCookieScope, url: HttpUrl) {
        dbBlocking { SourcePageCookieJars.deleteWhere { pageBucket(userId, source, url) } }
    }

    /** 清除某用户与指定前缀相关的内存缓存（例如删除书源后） */
    fun evictUser(userId: Long) {
        val prefix = "$userId|"
        synchronized(cache) { cache.keys.removeIf { it.startsWith(prefix) } }
        cookies.keys.removeIf { it.startsWith(prefix) }
    }

    /** 清理过期缓存 */
    fun cleanExpired() {
        val now = System.currentTimeMillis()
        dbBlocking {
            EngineCaches.deleteWhere { (EngineCaches.deadline greater 0L) and (EngineCaches.deadline less now) }
            SourcePageCookieJars.deleteWhere { lastExpiry lessEq now }
        }
        synchronized(cache) { cache.entries.removeIf { it.value.deadline != 0L && it.value.deadline < now } }
    }

}

internal fun JdbcTransaction.deleteEngineUserData(userId: Long) {
    EngineCaches.deleteWhere { EngineCaches.userId eq userId }
    Cookies.deleteWhere { Cookies.userId eq userId }
    SourcePageCookieJars.deleteWhere { SourcePageCookieJars.userId eq userId }
}

private data class StoredPageCookie(val header: String, val expiresAt: Long)

internal fun decodePageCookies(url: HttpUrl, value: String): List<Cookie> =
    GSON.fromJson(value, Array<StoredPageCookie>::class.java).mapNotNull { stored ->
        val parsed = Cookie.parse(url, stored.header) ?: return@mapNotNull null
        if (parsed.persistent) parsed.newBuilder().expiresAt(stored.expiresAt).build() else parsed
    }
