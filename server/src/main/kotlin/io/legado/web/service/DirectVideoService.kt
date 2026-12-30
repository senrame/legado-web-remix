package io.legado.web.service

import io.legado.app.data.entities.BaseSource
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.source.SourceHelp
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UnauthorizedException
import io.legado.web.auth.UserPrincipal
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class DirectVideoMedia(val token: String) {
    val path get() = "/api/video/direct/$token/media"
}

internal class DirectVideoTickets(private val users: UserService) {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")

    data class Session(val userId: Long, val version: Int, val expiresAt: Long) {
        val claims get() = "$userId.$version.$expiresAt"
    }

    data class Request(val ticket: String?, val target: String?)

    fun issue(userId: Long, version: Int, loginExpiresAt: Long): Session {
        val now = Instant.now().epochSecond
        if (loginExpiresAt <= now) throw UnauthorizedException()
        return Session(userId, version, minOf(loginExpiresAt, now + 7200))
    }

    fun url(media: DirectVideoMedia, session: Session, target: String? = null): String =
        HttpUrl.Builder().scheme("http").host("localhost").encodedPath(media.path)
            .apply {
                if (target != null) addQueryParameter("u", target)
                addQueryParameter("ticket", "${session.claims}.${sign(media, session, target)}")
            }.build().let { "${it.encodedPath}?${it.encodedQuery}" }

    fun verify(media: DirectVideoMedia, request: Request): Pair<UserPrincipal, Session> {
        val ticket = request.ticket ?: throw ForbiddenException()
        if (ticket.length > 100) throw ForbiddenException()
        val parts = ticket.split('.', limit = 4)
        if (parts.size != 4) throw ForbiddenException()
        val session = Session(
            parts[0].toLongOrNull() ?: throw ForbiddenException(),
            parts[1].toIntOrNull() ?: throw ForbiddenException(),
            parts[2].toLongOrNull()?.takeIf { it > Instant.now().epochSecond } ?: throw ForbiddenException(),
        )
        val expected = sign(media, session, request.target)
        if (!MessageDigest.isEqual(parts[3].toByteArray(), expected.toByteArray())) throw ForbiddenException()
        val account = users.findActive(session.userId)?.takeIf { it.tokenVersion == session.version } ?: throw ForbiddenException()
        return UserPrincipal(account.id, account.username, account.role) to session
    }

    private fun sign(media: DirectVideoMedia, session: Session, target: String?): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        val resource = if (target == null) "direct" else "child:$target"
        val payload = "${media.path}|${session.claims}|$resource"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.toByteArray()))
    }
}

data class DirectVideoInfo(
    val title: String,
    val sourceName: String,
    val hls: Boolean,
    val streamType: String,
    val progressKey: String,
)

/**
 * 书源脚本调用 java.openVideoPlayer(url, title, isFloat) 时的站内播放会话管理：
 * 按账号隔离，通过 SSE 通知当前活跃页面打开站内视频播放器，并复用 AudioService 的代理、HLS 与 Range 能力。
 */
class DirectVideoService(
    private val bridge: BrowserBridge,
    private val audioService: AudioService,
) : SourceHelp.VideoPlayerHandler {

    private data class Session(
        val token: String,
        val userId: Long,
        val source: BaseSource?,
        val url: String,
        val title: String,
        val sourceName: String,
        val createdAt: Long,
    )

    private val sessions = ConcurrentHashMap<String, Session>()

    companion object {
        private const val SESSION_TTL_MS = 2 * 3600_000L
        private const val MAX_SESSIONS = 500
    }

    override fun openVideoPlayer(source: BaseSource?, url: String, title: String, isFloat: Boolean): Boolean {
        val ctx = EngineContext.current ?: return false
        if (ctx.userId <= 0L || ctx.suppressUi || !bridge.hasListener(ctx.userId)) return false
        val target = url.trim()
        if (!isInlinePlaylist(target) && stripUrlOptions(target).toHttpUrlOrNull() == null) return false
        val now = System.currentTimeMillis()
        pruneExpired(now)
        val token = UUID.randomUUID().toString()
        val sourceName = source?.getTag()?.takeIf { it.isNotBlank() }.orEmpty()
        val sourceUrl = source?.getKey().orEmpty()
        val displayTitle = title.trim().ifEmpty { sourceName.ifEmpty { "视频播放" } }
        sessions[token] = Session(
            token = token,
            userId = ctx.userId,
            source = source,
            url = target,
            title = displayTitle,
            sourceName = sourceName,
            createdAt = now,
        )
        bridge.notifyVideoPlayer(ctx.userId, ctx.clientId, token, sourceName, sourceUrl, displayTitle)
        return true
    }

    suspend fun info(user: UserPrincipal, token: String): DirectVideoInfo {
        val session = requireSession(user, token)
        val streamType = audioService.probeDirectStreamType(user, session.source, session.url)
        return DirectVideoInfo(
            title = session.title,
            sourceName = session.sourceName,
            hls = streamType == MediaStreamType.HLS,
            streamType = streamType.wireName,
            progressKey = progressKey(user.id, session.source?.getKey().orEmpty(), session.url),
        )
    }

    internal suspend fun openMedia(
        user: UserPrincipal,
        token: String,
        range: String?,
        segment: String?,
        segmentUrl: (String) -> String,
        dashPrefixUrl: ((HttpUrl, Map<String, String>) -> String)? = null,
    ): AudioService.Upstream {
        val session = requireSession(user, token)
        val target = segment ?: session.url
        return audioService.openDirectMedia(
            user = user,
            source = session.source,
            target = target,
            range = range,
            isChildSegment = segment != null,
            segmentUrl = segmentUrl,
            dashPrefixUrl = dashPrefixUrl,
        )
    }

    internal suspend fun openDashSegment(
        user: UserPrincipal,
        token: String,
        targetSpec: String,
        range: String?,
    ): AudioService.Upstream {
        val session = requireSession(user, token)
        return audioService.openDirectMedia(
            user = user,
            source = session.source,
            target = targetSpec,
            range = range,
            isChildSegment = true,
            segmentUrl = { it },
            dashPrefixUrl = null,
        )
    }

    private fun requireSession(user: UserPrincipal, token: String): Session {
        val session = sessions[token] ?: throw NotFoundException("视频播放会话已过期，请重新打开")
        if (System.currentTimeMillis() - session.createdAt > SESSION_TTL_MS) {
            sessions.remove(token, session)
            throw NotFoundException("视频播放会话已过期，请重新打开")
        }
        if (session.userId != user.id) throw ForbiddenException()
        return session
    }

    private fun pruneExpired(now: Long) {
        sessions.entries.removeIf { now - it.value.createdAt > SESSION_TTL_MS }
        if (sessions.size >= MAX_SESSIONS) {
            val overflow = sessions.size - MAX_SESSIONS + 1
            sessions.values.sortedBy { it.createdAt }.take(overflow).forEach { sessions.remove(it.token) }
        }
    }

    private fun progressKey(userId: Long, sourceKey: String, url: String): String {
        val baseUrl = stripUrlOptions(url)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$userId|$sourceKey|$baseUrl".toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
