package io.legado.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.server.auth.authenticate
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.legado.web.auth.AUTH_JWT
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.user
import io.legado.web.service.RssEdit
import io.legado.web.service.RssService
import io.legado.web.service.RssUpdate
import io.legado.web.service.RssVideoSelection
import io.legado.web.service.SourceService
import io.legado.web.service.SourceConfigService
import io.legado.web.service.TtsService

private data class RssPageRequest(val category: Int = 0, val next: String? = null, val access: String? = null, val page: Int = 1)
private data class RssArticleRequest(val url: String = "", val access: String? = null)

fun Route.rssRoutes(service: RssService, sources: SourceService, tts: TtsService, login: SourceConfigService) = authenticate(AUTH_JWT) {
    route("/api/rss") {
        sourceLoginRoutes(login, service::loginSource)
        get { call.respond(service.list(call.user)) }
        get("/favorites") { call.respond(service.favorites(call.user)) }
        get("/export") { call.respond(service.export(call.user)) }
        post("/import") {
            val user = call.user
            val text = call.receiveText()
            call.respondLong { CountResponse(service.import(user, text)) }
        }
        post("/import-url") {
            val user = call.user
            val req = call.receive<ImportUrlRequest>()
            call.respondLong { CountResponse(service.importUrl(user, req.url)) }
        }
        post("/import-tts-url") { call.respond(tts.import(call.user, sources.fetchText(call.receive<ImportUrlRequest>().url))) }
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
            call.respond(service.article(call.user, call.longParam("id"), req.url, req.access))
        }
        post("/{id}/video") {
            call.respond(service.video(call.user, call.longParam("id"), call.receive<RssVideoSelection>()))
        }
        get("/{id}/video") {
            val q = call.request.queryParameters
            call.respondMedia(service.openVideo(call.user, call.longParam("id"), q["u"].orEmpty(), q["sig"],
                q["expires"]?.toLongOrNull() ?: 0, call.request.header(HttpHeaders.Range), q["token"]))
        }
        put("/{id}/state") {
            service.updateState(call.user, call.longParam("id"), call.receive<RssUpdate>())
            call.respond(OkResponse())
        }
    }
}
