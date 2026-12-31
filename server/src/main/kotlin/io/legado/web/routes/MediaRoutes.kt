package io.legado.web.routes

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import io.legado.app.data.entities.HttpTTS
import io.legado.web.auth.AUTH_JWT
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UnauthorizedException
import io.legado.web.auth.user
import io.legado.web.service.AudioService
import io.legado.web.service.ChapterMedia
import io.legado.web.service.ChapterMediaTickets
import io.legado.web.service.DashPrefixRegistry
import io.legado.web.service.DirectVideoMedia
import io.legado.web.service.DirectVideoService
import io.legado.web.service.DirectVideoTickets
import io.legado.web.service.FontService
import io.legado.web.service.TtsService
import io.legado.web.service.UserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import okhttp3.Response
import java.time.Instant

data class SpeakRequest(val text: String = "", val speed: Int = 10)
data class EdgeSpeakRequest(val text: String = "", val voice: String = "", val speed: Int = 10)
data class ProviderTestRequest(
    val id: Long? = null,
    val engine: TtsService.ProviderEngineInput = TtsService.ProviderEngineInput(),
    val text: String = "",
    val speed: Int = 10,
)
data class TtsTestRequest(val engine: HttpTTS = HttpTTS(), val text: String = "", val speed: Int = 10)

/** 音频响应只允许媒体类型；直接打开地址时禁止内容在本站执行 */
private fun safeMediaType(type: String?): ContentType {
    val t = type?.substringBefore(";")?.trim()?.lowercase().orEmpty()
    val ok = t.startsWith("audio/") || t.startsWith("video/") || t.contains("mpegurl") ||
        t == "video/mp2t" || t == "application/dash+xml"
    return if (ok) runCatching { ContentType.parse(t) }.getOrDefault(ContentType.Application.OctetStream)
    else ContentType.Application.OctetStream
}

private fun ApplicationCallSecurityHeaders(call: io.ktor.server.application.ApplicationCall) {
    call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
    call.response.header("X-Content-Type-Options", "nosniff")
    call.response.header(HttpHeaders.CacheControl, "private, no-store")
}

private fun validDirectToken(raw: String?): String? =
    raw?.takeIf { it.length in 1..64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }

/** 把上游响应原样转发（状态码、长度、Content-Range），支持剥离伪装图片头，边读边写 */
private class UpstreamContent(
    private val res: Response,
    private val scope: CoroutineScope,
    private val skipLeadingBytes: Int = 0,
    overrideContentType: String? = null,
) : OutgoingContent.ReadChannelContent() {
    override val status = if (skipLeadingBytes > 0 && res.code == 206) HttpStatusCode.OK else HttpStatusCode.fromValue(res.code)
    override val contentType = safeMediaType(overrideContentType ?: res.header("Content-Type"))
    override val contentLength = res.body.contentLength().takeIf { it >= 0 }?.let { len ->
        when {
            skipLeadingBytes <= 0 -> len
            skipLeadingBytes <= len -> len - skipLeadingBytes
            else -> null
        }
    }
    override val headers: Headers = headersOf(
        *listOfNotNull(
            if (skipLeadingBytes == 0) res.header("Content-Range")?.let { HttpHeaders.ContentRange to listOf(it) } else null,
            if (skipLeadingBytes == 0) res.header("Accept-Ranges")?.let { HttpHeaders.AcceptRanges to listOf(it) } else null,
        ).toTypedArray()
    )

    override fun readFrom() = scope.writer(Dispatchers.IO, autoFlush = true) {
        val input = res.body.byteStream()
        val buf = ByteArray(64 * 1024)
        var remainingSkip = skipLeadingBytes
        while (remainingSkip > 0) {
            val skipped = input.read(buf, 0, minOf(buf.size, remainingSkip))
            if (skipped < 0) return@writer
            remainingSkip -= skipped
        }
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            channel.writeFully(buf, 0, n)
        }
    }.channel
}

internal suspend fun io.ktor.server.application.ApplicationCall.respondMedia(upstream: AudioService.Upstream) {
    when (upstream) {
        is AudioService.Upstream.Playlist -> {
            ApplicationCallSecurityHeaders(this)
            respondText(upstream.text, ContentType.parse("application/vnd.apple.mpegurl"))
        }
        is AudioService.Upstream.DashManifest -> {
            ApplicationCallSecurityHeaders(this)
            respondText(upstream.text, ContentType.parse("application/dash+xml"))
        }
        is AudioService.Upstream.Media -> upstream.response.use { response ->
            // Own both the send and its producer, including when Ktor never opens the body.
            coroutineScope {
                ApplicationCallSecurityHeaders(this@respondMedia)
                if (!response.isSuccessful && upstream.refreshed) {
                    this@respondMedia.response.header("X-Media-Refreshed", "1")
                }
                respond(UpstreamContent(response, this, upstream.skipLeadingBytes, upstream.overrideContentType))
            }
        }
    }
}

/**
 * - GET  /api/shelf/{id}/audio/{index}/info?ticket=1   播放信息及章节播放票据
 * - GET  /api/shelf/{id}/audio/{index}/media          通过票据播放章节或 HLS/DASH 资源（支持 Range）
 * - GET  /api/shelf/{id}/audio/{index}/dash/{prefix}/{path...} 通过目录前缀令牌转发 DASH 分片
 * - GET  /api/shelf/{id}/audio/{index}/sub            章节副文（歌词 / 弹幕）
 * - GET  /api/video/direct/{token}/info               java.openVideoPlayer 站内视频播放信息及票据
 * - GET  /api/video/direct/{token}/media              通过票据播放站内直链视频或 HLS/DASH 资源
 * - GET  /api/video/direct/{token}/dash/{prefix}/{path...} 通过目录前缀令牌转发直链 DASH 分片
 * - /api/tts/…  在线朗读引擎：列表、新建、编辑、导入、导出、删除、试听、合成语音
 */
fun Route.mediaRoutes(
    audioService: AudioService,
    ttsService: TtsService,
    fontService: FontService,
    users: UserService,
    directVideoService: DirectVideoService? = null,
) {
    val tickets = ChapterMediaTickets(users)
    val directTickets = directVideoService?.let { DirectVideoTickets(users) }
    val dashPrefixes = DashPrefixRegistry(users)
    get("/api/shelf/{id}/audio/{index}/media") {
        val q = call.request.queryParameters
        val chapter = ChapterMedia(call.longParam("id"), call.intParam("index"))
        val request = ChapterMediaTickets.Request(q["ticket"], q["refresh"] == "1", q["u"])
        val (user, session) = tickets.verify(chapter, request)
        val scopeKey = "chapter:${chapter.bookId}:${chapter.index}"
        call.respondMedia(
            audioService.openMedia(
                user = user,
                chapter = chapter,
                range = call.request.header(HttpHeaders.Range),
                refresh = request.refresh,
                segment = request.target,
                segmentUrl = { target -> tickets.url(chapter, session, target = target) },
                dashPrefixUrl = { baseDir, fwdHeaders ->
                    val prefix = dashPrefixes.register(user.id, session.version, session.expiresAt, scopeKey, baseDir, fwdHeaders)
                    "/api/shelf/${chapter.bookId}/audio/${chapter.index}/dash/$prefix/"
                },
            )
        )
    }
    get("/api/shelf/{id}/audio/{index}/dash/{prefix}/{path...}") {
        val chapter = ChapterMedia(call.longParam("id"), call.intParam("index"))
        val scopeKey = "chapter:${chapter.bookId}:${chapter.index}"
        val rawUri = call.request.local.uri
        val rawQuery = rawUri.substringAfter('?', "").takeIf { rawUri.contains('?') }
        val (user, targetSpec) = dashPrefixes.resolve(
            token = call.parameters["prefix"],
            expectedScopeKey = scopeKey,
            pathSegments = call.parameters.getAll("path").orEmpty(),
            rawQuery = rawQuery,
        )
        call.respondMedia(audioService.openDashSegment(user, chapter, targetSpec, call.request.header(HttpHeaders.Range)))
    }
    if (directVideoService != null && directTickets != null) {
        get("/api/video/direct/{token}/media") {
            val token = validDirectToken(call.parameters["token"]) ?: throw ForbiddenException()
            val q = call.request.queryParameters
            val media = DirectVideoMedia(token)
            val request = DirectVideoTickets.Request(q["ticket"], q["u"])
            val (user, session) = directTickets.verify(media, request)
            val scopeKey = "direct:$token"
            call.respondMedia(
                directVideoService.openMedia(
                    user = user,
                    token = token,
                    range = call.request.header(HttpHeaders.Range),
                    segment = request.target,
                    segmentUrl = { target -> directTickets.url(media, session, target = target) },
                    dashPrefixUrl = { baseDir, fwdHeaders ->
                        val prefix = dashPrefixes.register(user.id, session.version, session.expiresAt, scopeKey, baseDir, fwdHeaders)
                        "/api/video/direct/$token/dash/$prefix/"
                    },
                )
            )
        }
        get("/api/video/direct/{token}/dash/{prefix}/{path...}") {
            val token = validDirectToken(call.parameters["token"]) ?: throw ForbiddenException()
            val scopeKey = "direct:$token"
            val rawUri = call.request.local.uri
            val rawQuery = rawUri.substringAfter('?', "").takeIf { rawUri.contains('?') }
            val (user, targetSpec) = dashPrefixes.resolve(
                token = call.parameters["prefix"],
                expectedScopeKey = scopeKey,
                pathSegments = call.parameters.getAll("path").orEmpty(),
                rawQuery = rawQuery,
            )
            call.respondMedia(directVideoService.openDashSegment(user, token, targetSpec, call.request.header(HttpHeaders.Range)))
        }
    }
    authenticate(AUTH_JWT) {
        get("/api/shelf/{id}/audio/{index}/sub") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(audioService.subContent(call.user, call.longParam("id"), call.intParam("index")))
        }
        get("/api/shelf/{id}/audio/{index}/info") {
            val q = call.request.queryParameters
            val user = call.user
            val chapter = ChapterMedia(call.longParam("id"), call.intParam("index"))
            val refresh = q["refresh"] == "1"
            val info = audioService.info(user, chapter.bookId, chapter.index, refresh, playback = q["ticket"] == "1")
            val chapterType = info["chapterType"] as? String
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            if (q["ticket"] == "1" && chapterType != "text" && chapterType != "image") {
                val jwt = call.principal<JWTPrincipal>()?.payload ?: throw UnauthorizedException()
                val expires = jwt.expiresAtAsInstant?.epochSecond ?: throw UnauthorizedException()
                val session = tickets.issue(user.id, jwt.getClaim("ver").asInt() ?: 0, expires)
                call.respond(info + mapOf("src" to tickets.url(chapter, session, refresh), "expiresIn" to session.expiresAt - Instant.now().epochSecond))
            } else call.respond(info)
        }
        if (directVideoService != null && directTickets != null) {
            get("/api/video/direct/{token}/info") {
                val token = validDirectToken(call.parameters["token"])
                    ?: throw NotFoundException("视频播放会话已过期，请重新打开")
                val user = call.user
                val info = directVideoService.info(user, token)
                val jwt = call.principal<JWTPrincipal>()?.payload ?: throw UnauthorizedException()
                val expires = jwt.expiresAtAsInstant?.epochSecond ?: throw UnauthorizedException()
                val session = directTickets.issue(user.id, jwt.getClaim("ver").asInt() ?: 0, expires)
                val media = DirectVideoMedia(token)
                call.response.header(HttpHeaders.CacheControl, "private, no-store")
                call.respond(
                    mapOf(
                        "title" to info.title,
                        "sourceName" to info.sourceName,
                        "hls" to info.hls,
                        "streamType" to info.streamType,
                        "progressKey" to info.progressKey,
                        "src" to directTickets.url(media, session),
                        "expiresIn" to (session.expiresAt - Instant.now().epochSecond),
                    )
                )
            }
        }
        get("/api/tts") { call.respond(ttsService.list(call.user)) }
        get("/api/tts/export") { call.respond(ttsService.export(call.user)) }
        post("/api/tts/import") { call.respond(ttsService.import(call.user, call.receiveText())) }
        // ---------- 阅读字体 ----------
        get("/api/fonts") { call.respond(fontService.list(call.user)) }
        /** 上传字体：请求体为字体文件，?name= 为文件名 */
        post("/api/fonts") {
            val max = io.legado.web.service.FontService.MAX_SIZE
            call.request.contentLength()?.let { if (it > max) throw io.legado.web.auth.BadRequestException("字体文件过大（最大 30MB）") }
            val tmp = java.io.File.createTempFile("font-", ".tmp")
            try {
                val channel = call.receiveChannel()
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        total += n
                        if (total > max) throw io.legado.web.auth.BadRequestException("字体文件过大（最大 30MB）")
                        out.write(buf, 0, n)
                    }
                }
                call.respond(fontService.add(call.user, tmp, call.request.queryParameters["name"].orEmpty()))
            } finally {
                tmp.delete()
            }
        }
        /** 字体文件：内容不会变（修改就是新的 id），可以长期缓存 */
        get("/api/fonts/{id}/file") {
            val (file, format) = fontService.get(call.user, call.longParam("id"))
            call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            call.respondBytes(file.readBytes(), ContentType.parse(io.legado.web.service.FontService.contentType(format)))
        }
        delete("/api/fonts/{id}") {
            fontService.delete(call.user, call.longParam("id"))
            call.respond(OkResponse())
        }

        get("/api/tts/providers") { call.respond(ttsService.providers()) }
        post("/api/tts/provider/voices") {
            ApplicationCallSecurityHeaders(call)
            call.respond(ttsService.providerVoices(call.user, call.receive<TtsService.ProviderVoicesInput>()))
        }
        get("/api/tts/edge/voices") { call.respond(ttsService.edgeVoices()) }
        post("/api/tts/edge/speak") {
            val req = call.receive<EdgeSpeakRequest>()
            val audio = ttsService.edgeSpeak(req.text, req.voice, req.speed)
            ApplicationCallSecurityHeaders(call)
            call.respondBytes(audio.bytes, safeMediaType(audio.contentType))
        }
        get("/api/tts/provider/{id}") { call.respond(ttsService.getProvider(call.user, call.longParam("id"))) }
        post("/api/tts/provider") {
            call.respond(ttsService.saveProvider(call.user, null, call.receive<TtsService.ProviderEngineInput>()))
        }
        put("/api/tts/provider/{id}") {
            call.respond(ttsService.saveProvider(call.user, call.longParam("id"), call.receive<TtsService.ProviderEngineInput>()))
        }
        post("/api/tts/provider/test") {
            val req = call.receive<ProviderTestRequest>()
            val audio = ttsService.testProvider(call.user, req.id, req.engine, req.text, req.speed)
            ApplicationCallSecurityHeaders(call)
            call.respondBytes(audio.bytes, safeMediaType(audio.contentType))
        }
        get("/api/tts/{id}") { call.respond(ttsService.get(call.user, call.longParam("id"))) }
        post("/api/tts") { call.respond(ttsService.save(call.user, null, call.receive<HttpTTS>())) }
        put("/api/tts/{id}") { call.respond(ttsService.save(call.user, call.longParam("id"), call.receive<HttpTTS>())) }
        post("/api/tts/test") {
            val req = call.receive<TtsTestRequest>()
            val audio = ttsService.test(call.user, req.engine, req.text, req.speed)
            ApplicationCallSecurityHeaders(call)
            call.respondBytes(audio.bytes, safeMediaType(audio.contentType))
        }
        delete("/api/tts/{id}") {
            ttsService.delete(call.user, call.longParam("id"))
            call.respond(OkResponse())
        }
        post("/api/tts/{id}/speak") {
            val req = call.receive<SpeakRequest>()
            val audio = ttsService.speak(call.user, call.longParam("id"), req.text, req.speed)
            ApplicationCallSecurityHeaders(call)
            call.respondBytes(audio.bytes, safeMediaType(audio.contentType))
        }
    }
}
