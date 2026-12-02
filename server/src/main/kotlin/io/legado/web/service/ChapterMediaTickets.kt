package io.legado.web.service

import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.UnauthorizedException
import io.legado.web.auth.UserPrincipal
import okhttp3.HttpUrl
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class ChapterMedia(val bookId: Long, val index: Int) {
    val path get() = "/api/shelf/$bookId/audio/$index/media"
}

internal class ChapterMediaTickets(private val users: UserService) {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")

    data class Session(val userId: Long, val version: Int, val expiresAt: Long) {
        val claims get() = "$userId.$version.$expiresAt"
    }

    fun issue(userId: Long, version: Int, loginExpiresAt: Long): Session {
        val now = Instant.now().epochSecond
        if (loginExpiresAt <= now) throw UnauthorizedException()
        return Session(userId, version, minOf(loginExpiresAt, now + 7200))
    }

    fun url(chapter: ChapterMedia, session: Session, refresh: Boolean = false, target: String? = null): String =
        HttpUrl.Builder().scheme("http").host("localhost").encodedPath(chapter.path)
            .apply {
                if (refresh) addQueryParameter("refresh", "1")
                if (target != null) addQueryParameter("u", target)
                addQueryParameter("ticket", "${session.claims}.${sign(chapter, session, refresh, target)}")
            }.build().let { "${it.encodedPath}?${it.encodedQuery}" }

    fun verify(chapter: ChapterMedia, request: Request): Pair<UserPrincipal, Session> {
        val ticket = request.ticket ?: throw ForbiddenException()
        if (ticket.length > 100) throw ForbiddenException()
        val parts = ticket.split('.', limit = 4)
        if (parts.size != 4) throw ForbiddenException()
        val session = Session(
            parts[0].toLongOrNull() ?: throw ForbiddenException(),
            parts[1].toIntOrNull() ?: throw ForbiddenException(),
            parts[2].toLongOrNull()?.takeIf { it > Instant.now().epochSecond } ?: throw ForbiddenException(),
        )
        val expected = sign(chapter, session, request.refresh, request.target)
        if (!MessageDigest.isEqual(parts[3].toByteArray(), expected.toByteArray())) throw ForbiddenException()
        val account = users.findActive(session.userId)?.takeIf { it.tokenVersion == session.version } ?: throw ForbiddenException()
        return UserPrincipal(account.id, account.username, account.role) to session
    }

    data class Request(val ticket: String?, val refresh: Boolean, val target: String?)

    private fun sign(chapter: ChapterMedia, session: Session, refresh: Boolean, target: String?): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        // Distinguish the chapter entry point from every exact playlist child URL, including its rule options.
        val resource = if (target == null) "chapter" else "child:$target"
        val payload = "${chapter.path}|${session.claims}|$refresh|$resource"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.toByteArray()))
    }
}
