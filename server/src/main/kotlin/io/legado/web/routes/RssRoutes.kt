package io.legado.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.BadContentTypeFormatException
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.contentCharset
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.readBuffer
import io.legado.web.ErrorResponse
import io.legado.web.auth.AUTH_JWT
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.UnauthorizedException
import io.legado.web.auth.user
import io.legado.web.i18n.Messages
import io.legado.web.service.RssEdit
import io.legado.web.service.RssMediaSession
import io.legado.web.service.RssMediaTicket
import io.legado.web.service.RssService
import io.legado.web.service.RssUpdate
import io.legado.web.service.RssVideoSelection
import io.legado.web.service.SourceService
import io.legado.web.service.SourceConfigService
import io.legado.web.service.TtsService
import io.legado.web.service.UserService

private data class RssPageRequest(val category: Int = 0, val next: String? = null, val access: String? = null, val page: Int = 1)
private data class RssArticleRequest(val url: String = "", val access: String? = null)
private data class RssAudioRequest(val url: String = "", val access: String? = null, val title: String = "")
// Keep the existing 4 Mi UTF-16 code-unit limit, even for multibyte JSON encodings.
private const val MAX_RSS_IMPORT_BYTES = 16L * 1024 * 1024

fun Route.rssRoutes(service: RssService, sources: SourceService, tts: TtsService, login: SourceConfigService) = authenticate(AUTH_JWT) {
    route("/api/rss") {
        sourceLoginRoutes(login, service::loginSource)
        get { call.respond(service.list(call.user)) }
        get("/favorites") { call.respond(service.favorites(call.user)) }
        get("/export") { call.respond(service.export(call.user)) }
        post("/import") {
            val user = call.user
            val tooLarge = ErrorResponse(Messages.translate(call, "订阅源文件过大"))
            if ((call.request.contentLength() ?: 0) > MAX_RSS_IMPORT_BYTES) {
                return@post call.respond(HttpStatusCode.PayloadTooLarge, tooLarge)
            }
            val charset = try {
                call.request.contentCharset() ?: Charsets.UTF_8
            } catch (cause: BadContentTypeFormatException) {
                throw io.ktor.server.plugins.BadRequestException("Illegal Content-Type format: ${call.request.headers[HttpHeaders.ContentType]}", cause)
            }
            val body = call.receiveChannel().readBuffer(MAX_RSS_IMPORT_BYTES + 1)
            if (body.size > MAX_RSS_IMPORT_BYTES) {
                return@post call.respond(HttpStatusCode.PayloadTooLarge, tooLarge)
            }
            val text = body.readText(charset)
            call.respondLong { CountResponse(service.import(user, text)) }
        }
        post("/import-url") {
            val user = call.user
            val req = call.receive<ImportUrlRequest>()
            call.respondLong { CountResponse(service.importUrl(user, req.url)) }
        }
        post("/import-tts-url") {
            val user = call.user
            tts.requireImportPermission(user)
            val req = call.receive<ImportUrlRequest>()
            call.respond(tts.import(user, sources.fetchText(req.url)))
        }
        get("/{id}/edit") { call.respond(service.edit(call.user, call.longParam("id"))) }
        put("/{id}") {
            val req = call.receive<RssEdit>()
            service.save(call.user, call.longParam("id"), req.config ?: throw BadRequestException("订阅源 JSON 格式错误"), req.shared)
            call.respond(OkResponse())
        }
        delete("/{id}") {
            service.remove(call.user, call.longParam("id"))
            call.respond(OkResponse())
        }
        get("/{id}/categories") { call.respond(service.categories(call.user, call.longParam("id")).map { it.name }) }
        post("/{id}/page") {
            val req = call.receive<RssPageRequest>()
            call.respond(service.page(call.user, call.longParam("id"), req.category, req.next, req.access, req.page.coerceIn(1, 500)))
        }
        get("/{id}/single") {
            val category = call.request.queryParameters["category"]?.toIntOrNull() ?: 0
            call.respond(service.single(call.user, call.longParam("id"), category))
        }
        post("/{id}/article") {
            val req = call.receive<RssArticleRequest>()
            val jwt = call.principal<JWTPrincipal>()?.payload
            val session = jwt?.expiresAtAsInstant?.epochSecond?.let { exp ->
                RssMediaSession(jwt.getClaim("ver").asInt() ?: 0, exp)
            }
            call.respond(service.article(call.user, call.longParam("id"), req.url, req.access, session))
        }
        post("/{id}/audio") {
            val req = call.receive<RssAudioRequest>()
            val jwt = call.principal<JWTPrincipal>()?.payload ?: throw UnauthorizedException()
            val expires = jwt.expiresAtAsInstant?.epochSecond ?: throw UnauthorizedException()
            val session = RssMediaSession(jwt.getClaim("ver").asInt() ?: 0, expires)
            call.respond(service.audioTicket(call.user, call.longParam("id"), req.url, req.access, req.title, session))
        }
        post("/{id}/video") {
            val selection = call.receive<RssVideoSelection>()
            val jwt = call.principal<JWTPrincipal>()?.payload ?: throw UnauthorizedException()
            val expires = jwt.expiresAtAsInstant?.epochSecond ?: throw UnauthorizedException()
            val session = RssMediaSession(jwt.getClaim("ver").asInt() ?: 0, expires)
            call.respond(service.video(call.user, call.longParam("id"), selection, session))
        }
        put("/{id}/state") {
            service.updateState(call.user, call.longParam("id"), call.receive<RssUpdate>())
            call.respond(OkResponse())
        }
    }
}

internal fun Route.rssMediaRoutes(service: RssService, users: UserService) {
    get("/api/rss/{id}/media") {
        val q = call.request.queryParameters
        val ticket = RssMediaTicket(
            q["uid"]?.toLongOrNull() ?: throw ForbiddenException(),
            q["ver"]?.toIntOrNull() ?: throw ForbiddenException(),
            q["expires"]?.toLongOrNull() ?: throw ForbiddenException(),
            q["u"] ?: throw ForbiddenException(),
            q["sig"]?.takeIf { it.length == 43 } ?: throw ForbiddenException(),
            q["ck"]?.takeIf { it.length in 16..48 },
        )
        call.respondMedia(service.openMedia(call.longParam("id"), ticket, call.request.header(HttpHeaders.Range), users))
    }
}
