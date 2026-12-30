package io.legado.app.help.engine

import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.SourceScriptCookies
import okhttp3.Cookie
import okhttp3.HttpUrl
import okio.ByteString.Companion.encodeUtf8

class SourceCookieScope internal constructor(type: Class<*>, id: Long?, key: String) {
    internal val storageKey = "${type.name}\u0000${id ?: ""}\u0000$key".encodeUtf8().sha256().hex()
    internal val bookSourceId = id.takeIf { type == BookSource::class.java }
    internal val rssSourceId = id.takeIf { type == RssSource::class.java }
}

internal fun BaseSource.cookieScope() = SourceCookieScope(javaClass, when (this) {
    is BookSource -> runtimeId
    is RssSource -> runtimeId
    else -> null
}, getKey())

internal fun sourceScriptCookies(source: BaseSource?) = SourceScriptCookies(source?.cookieScope())

/** Durable cookie handoff by account, source and exact setting host. */
internal object SourcePageCookies {
    fun save(userId: Long, source: SourceCookieScope, url: HttpUrl, cookies: List<Cookie>, fromPage: Boolean = false) {
        if (cookies.isEmpty()) return
        Engine.store.updateSourcePageCookies(userId, source, url) { previous ->
            PageCookieJar(previous).apply { save(url, cookies, fromPage) }.snapshot()
        }
    }

    fun matching(userId: Long, source: SourceCookieScope, url: HttpUrl, forDocument: Boolean = false): List<Cookie> =
        Engine.store.getSourcePageCookies(userId, source, url).matching(url, forDocument)

    /** Keep rotations of handed-off cookies out of the legacy site-wide jar. */
    fun refresh(userId: Long, source: SourceCookieScope, url: HttpUrl, cookies: List<Cookie>): List<Cookie> {
        if (cookies.isEmpty()) return cookies
        val store = Engine.store
        if (store.getSourcePageCookies(userId, source, url).isEmpty()) return cookies
        var legacy = cookies
        store.updateSourcePageCookies(userId, source, url) { previous ->
            val names = previous.mapTo(hashSetOf()) { it.name }
            val (scoped, other) = cookies.partition { it.name in names }
            legacy = other
            PageCookieJar(previous).apply { save(url, scoped) }.snapshot()
        }
        return legacy
    }

    fun clear(userId: Long, source: SourceCookieScope, url: HttpUrl) {
        Engine.store.deleteSourcePageCookies(userId, source, url)
    }
}

/** One exact host bucket, regardless of the Domain attributes of the cookies it contains. */
internal class PageCookieJar(initial: List<Cookie> = emptyList()) {
    private val cookies = initial.associateByTo(linkedMapOf()) { it.name to it.path }

    @Synchronized
    fun save(url: HttpUrl, incoming: List<Cookie>, fromPage: Boolean = false) {
        val now = System.currentTimeMillis()
        cookies.values.removeIf { it.expiresAt <= now }
        for (cookie in incoming) {
            if (cookie.name.length + cookie.value.length + 1 > MAX_PAGE_COOKIE) continue
            val key = cookie.name to cookie.path
            val previous = cookies[key]
            if (fromPage && (cookie.httpOnly || previous?.httpOnly == true)) continue
            if (!url.isHttps && (cookie.secure || previous?.secure == true)) continue
            if (cookie.expiresAt <= now || (fromPage && cookie.value.isEmpty())) {
                cookies.remove(key)
            } else {
                cookies[key] = cookie
                if (cookies.size > 50) cookies.remove(cookies.keys.first())
            }
        }
    }

    @Synchronized
    fun matching(url: HttpUrl): List<Cookie> = cookies.values.matching(url)

    @Synchronized
    fun snapshot(): List<Cookie> = cookies.values.toList()

    @Synchronized
    fun blocksPageWrite(url: HttpUrl, cookie: Cookie): Boolean {
        val previous = cookies[cookie.name to cookie.path] ?: return false
        return previous.expiresAt > System.currentTimeMillis() && (previous.httpOnly || (!url.isHttps && previous.secure))
    }
}

private fun Iterable<Cookie>.matching(url: HttpUrl, forDocument: Boolean = false): List<Cookie> {
    val now = System.currentTimeMillis()
    return filter { it.expiresAt > now && it.matches(url) && (!forDocument || !it.httpOnly) }
        .sortedByDescending { it.path.length }
}

internal const val MAX_PAGE_COOKIE = 8192

internal fun List<Cookie>.withFallbackCookieHeader(fallback: String?): String {
    if (isEmpty()) return fallback.orEmpty()
    val scopedNames = mapTo(hashSetOf()) { it.name }
    val other = CookieStore.cookieToMap(fallback.orEmpty()).filterKeys { it !in scopedNames }
    return listOfNotNull(joinToString("; ") { "${it.name}=${it.value}" }, CookieStore.mapToCookie(other)).joinToString("; ")
}
