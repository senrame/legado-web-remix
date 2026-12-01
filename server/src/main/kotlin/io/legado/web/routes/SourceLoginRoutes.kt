package io.legado.web.routes

import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.legado.app.data.entities.BaseSource
import io.legado.web.auth.UserPrincipal
import io.legado.web.auth.user
import io.legado.web.service.SourceConfigService

internal fun Route.sourceLoginRoutes(service: SourceConfigService, resolve: suspend (UserPrincipal, Long) -> BaseSource) {
    route("/{id}") {
        get("/login") {
            val id = call.longParam("id")
            call.respond(service.loginConfig(call.user, id, resolve(call.user, id)))
        }
        post("/login") {
            val body = call.receive<LoginRequestBody>()
            call.respondLong { service.login(call.user, resolve(call.user, call.longParam("id")), body.info) }
        }
        post("/web-login") {
            call.respondLong { service.webLogin(call.user, resolve(call.user, call.longParam("id"))) }
        }
        post("/login-info") {
            val body = call.receive<LoginRequestBody>()
            service.saveLoginInfo(call.user, resolve(call.user, call.longParam("id")), body.info)
            call.respond(OkResponse())
        }
        post("/action") {
            val body = call.receive<ActionRequestBody>()
            call.respondLong { service.runAction(call.user, resolve(call.user, call.longParam("id")), body.action, body.info, body.isLongClick) }
        }
        post("/login/v2/render") {
            val body = call.receive<LoginV2RenderBody>()
            call.respondLong { service.loginV2Render(call.user, resolve(call.user, call.longParam("id")), body.state) }
        }
        post("/login/v2/action") {
            val body = call.receive<LoginV2ActionBody>()
            call.respondLong { service.loginV2Action(call.user, resolve(call.user, call.longParam("id")), body.action, body.state, body.form) }
        }
        delete("/login") {
            service.logout(call.user, resolve(call.user, call.longParam("id")))
            call.respond(OkResponse())
        }
        get("/cookie") {
            call.respond(service.getCookie(call.user, resolve(call.user, call.longParam("id")), call.request.queryParameters["url"]))
        }
        post("/cookie") {
            val body = call.receive<CookieBody>()
            call.respond(service.setCookie(call.user, resolve(call.user, call.longParam("id")), body.url, body.cookie))
        }
        put("/variable") {
            service.setVariable(call.user, resolve(call.user, call.longParam("id")), call.receive<VariableBody>().variable)
            call.respond(OkResponse())
        }
    }
}
