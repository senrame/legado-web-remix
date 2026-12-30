package io.legado.web

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import io.legado.web.service.ai.AiModelInput
import io.legado.web.service.ai.AiModelService
import io.legado.web.service.ai.AiRepairPayload
import io.legado.web.service.ai.AiRepairService
import io.legado.web.service.ai.CreateSourceRequest
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiCreateConfirmationTest {
    @Test
    fun ordinaryTemplatesAndRequestOptionsDoNotRequireConfirmation() {
        val ordinary = """/search?q={{key}}&p={{page}}&mode=<first,next>,{"method":"POST","body":{"q":"{{key}}","page":{{page}},"js":"data"}}"""
        val source = BookSource(bookSourceUrl = "https://source.test/", searchUrl = ordinary)
        val diff = AiRepairPayload.diff(BookSource(), source).single()
        assertEquals("searchUrl", diff.field)
        assertEquals(ordinary, diff.new)
        assertFalse(diff.javascript)
        assertTrue(AiRepairPayload.searchUrlNeedsConfirmation("""/search,{'bodyJs':'result'}"""))
        assertTrue(AiRepairPayload.searchUrlNeedsConfirmation("""/search,{"webView":true,"web\u004as":"document.title"}"""))
        assertTrue(AiRepairPayload.searchUrlNeedsConfirmation("""/search,{"bodyJs":<"result",null>}"""))
        assertTrue(AiRepairPayload.searchUrlNeedsConfirmation("/search?q={{key.trim()}}"))
    }

    @Test
    fun creationConfirmsDecodedSearchOptionsBeforeCheckingTheCandidate() = runBlocking<Unit> {
        val db = Files.createTempFile("ai-create-fixture-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${db.absolutePath}", "", "", 1))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val searchUrl = """/search?q={{key}}&page={{page}},{"\u006as":"result"}"""
        val searches = AtomicInteger()
        val completions = AtomicInteger()
        server.createContext("/") { exchange ->
            exchange.use {
                val body = when (exchange.requestURI.path) {
                    "/v1/chat/completions" -> {
                        val reply = if (completions.getAndIncrement() == 0) GSON.toJson(mapOf(
                            "searchUrl" to searchUrl,
                            "ruleSearch" to mapOf("bookList" to "@css:.result", "name" to "@css:a@text", "bookUrl" to "@css:a@href")
                        )) else """{"noPatch":"noResults"}"""
                        GSON.toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to reply)))))
                    }
                    "/search" -> { searches.incrementAndGet(); "<p>No results</p>" }
                    else -> "<form action='/search'><input name='q'></form>"
                }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val settings = SettingService()
            val models = AiModelService()
            val repair = AiRepairService(SourceService(settings, UserService(settings)), models, settings)
            val user = UserPrincipal(1, "admin", "admin")
            val model = models.save(user, null, AiModelInput("fixture", "$base/v1", "fixture", "fixture-key"))
            val request = CreateSourceRequest(base, "sample", model.id)
            val events = mutableListOf<JsonObject>()
            repair.create(user, request) { events += GSON.toJsonTree(it).asJsonObject }
            assertEquals(0, searches.get())
            val awaiting = events.single { it["type"].asString == "awaiting-confirmation" }
            assertEquals("end", events.last()["type"].asString)
            val diff = awaiting["diff"].asJsonArray.map { it.asJsonObject }.single { it["field"].asString == "searchUrl" }
            assertEquals(searchUrl, diff["new"].asString)
            assertTrue(diff["javascript"].asBoolean)
            val confirmed = request.copy(confirmationToken = awaiting["confirmationToken"].asString)
            assertFailsWith<BadRequestException> { repair.create(user, confirmed.copy(keyword = "different")) {} }
            events.clear()
            repair.create(user, confirmed) { events += GSON.toJsonTree(it).asJsonObject }
            assertEquals(1, searches.get())
            assertTrue(events.any { it["type"].asString == "detect-failed" })
            assertFailsWith<BadRequestException> { repair.create(user, confirmed) {} }
        } finally {
            server.stop(0)
        }
    }
}
