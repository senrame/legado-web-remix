package io.legado.web

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.service.ai.AiApiFormat
import io.legado.web.service.ai.AiChatClient
import io.legado.web.service.ai.AiModelInput
import io.legado.web.service.ai.AiPrompt
import io.legado.web.service.ai.AiStreamProgress
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiChatClientTest {
    @Test
    fun completionRejectsEmptyReasoningOnlyAndTruncatedResults() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var choice: Map<String, Any?> = emptyMap()
        server.createContext("/chat/completions") { exchange ->
            val body = GSON.toJson(mapOf("choices" to listOf(choice))).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val client = AiChatClient()
            val config = AiModelInput(baseUrl = "http://127.0.0.1:${server.address.port}", model = "test", apiKey = "test-key", stream = false)
            listOf(
                mapOf("message" to mapOf("content" to "")) to "AI 模型返回内容为空",
                mapOf("message" to mapOf("content" to null, "reasoning_content" to "thinking")) to "模型只返回了推理内容，没有给出结果（可调大最大令牌数或换非推理模型）",
                mapOf("message" to mapOf("content" to "partial"), "finish_reason" to "length") to "AI 模型输出被最大令牌数截断，请调大最大令牌数",
            ).forEach { (response, expected) ->
                choice = response
                assertEquals(expected, assertFailsWith<BadRequestException> { client.complete(config, "test") }.message)
            }
            choice = mapOf("message" to mapOf("content" to "OK"), "finish_reason" to "stop")
            assertEquals("OK", client.complete(config, "test"))
        } finally { server.stop(0) }
    }

    @Test
    fun httpErrorsExposeStatusAndBoundedRedactedProviderReason() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val key = "private-provider-key"
        server.createContext("/chat/completions") { exchange ->
            val body = """{"error":"quota exhausted", "api_key":"$key", "Authorization":"Bearer other-secret", "extra":"${"x".repeat(300)}"}""".toByteArray()
            exchange.sendResponseHeaders(429, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val error = assertFailsWith<BadRequestException> {
                AiChatClient().complete(AiModelInput(baseUrl = "http://127.0.0.1:${server.address.port}", apiKey = key), "test")
            }.message.orEmpty()
            assertTrue(error.contains("429"))
            assertTrue(error.contains("quota exhausted"))
            assertFalse(error.contains(key))
            assertFalse(error.contains("other-secret"))
            assertTrue(error.length <= 220)
        } finally { server.stop(0) }
    }

    @Test
    fun chatCompletionsSseStreamingEmitsProgressAndHandlesTruncation() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val key = "stream-secret-key"
        var sseBody = ""
        server.createContext("/chat/completions") { exchange ->
            val bytes = sseBody.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            val client = AiChatClient()
            val config = AiModelInput(
                baseUrl = "http://127.0.0.1:${server.address.port}",
                model = "reasoner",
                apiKey = key,
                apiFormat = AiApiFormat.CHAT_COMPLETIONS.wire,
                stream = true,
            )
            sseBody = listOf(
                """data: {"choices":[{"delta":{"reasoning_content":"Inspecting selector with $key"}}]}""",
                """data: {"choices":[{"delta":{"content":"{\"bookList\":"}}]}""",
                """data: {"choices":[{"delta":{"content":"\".book\"}"},"finish_reason":"stop"}]}""",
                "data: [DONE]",
            ).joinToString("\n\n") + "\n\n"
            val progress = CopyOnWriteArrayList<AiStreamProgress>()
            val out = client.complete(config, AiPrompt(system = "sys", user = "usr", jsonObject = true)) { progress += it }
            assertEquals("""{"bookList":".book"}""", out)
            assertTrue(progress.any { it.phase == "reasoning" && it.reasoningChars > 0 })
            assertTrue(progress.any { it.phase == "output" && it.outputChars > 0 })
            assertTrue(progress.none { it.preview.contains(key) })

            sseBody = listOf(
                """data: {"choices":[{"delta":{"reasoning_content":"thinking forever"},"finish_reason":"length"}]}""",
                "data: [DONE]",
            ).joinToString("\n\n") + "\n\n"
            val truncated = assertFailsWith<BadRequestException> { client.complete(config, AiPrompt(user = "usr")) }.message.orEmpty()
            assertTrue(truncated.contains("最大令牌数截断"))
        } finally { server.stop(0) }
    }

    @Test
    fun responsesApiSupportsJsonAndSseStreamingAndMapsParameters() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<JsonObject>()
        var mode = "json"
        server.createContext("/responses") { exchange ->
            requests += JsonParser.parseString(exchange.requestBody.bufferedReader().readText()).asJsonObject
            when (mode) {
                "json" -> {
                    val body = GSON.toJson(mapOf(
                        "status" to "completed",
                        "output" to listOf(
                            mapOf("type" to "reasoning", "summary" to listOf(mapOf("type" to "summary_text", "text" to "checked"))),
                            mapOf("type" to "message", "content" to listOf(mapOf("type" to "output_text", "text" to """{"bookList":"@css:.item"}"""))),
                        ),
                    )).toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "sse" -> {
                    val body = listOf(
                        "event: response.output_item.added\ndata: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"reasoning\"}}",
                        "event: response.reasoning_summary_text.delta\ndata: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"Checking markup\"}",
                        "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"{\\\"name\\\":\"}",
                        "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"\\\"@css:a@text\\\"}\"}",
                        "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}",
                    ).joinToString("\n\n").toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "incomplete" -> {
                    val body = listOf(
                        "event: response.output_item.added\ndata: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"reasoning\"}}",
                        "event: response.incomplete\ndata: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}",
                    ).joinToString("\n\n").toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                "failed" -> {
                    val body = "event: response.failed\ndata: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{\"message\":\"rate limited\"}}}\n\n".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            }
            exchange.close()
        }
        server.start()
        try {
            val client = AiChatClient()
            val config = AiModelInput(
                baseUrl = "http://127.0.0.1:${server.address.port}",
                model = "gpt-5",
                apiKey = "resp-key",
                temperature = null,
                maxTokens = 2048,
                apiFormat = AiApiFormat.RESPONSES.wire,
                stream = false,
                reasoningEffort = "medium",
            )
            val jsonResult = client.complete(config, AiPrompt(system = "sys prompt", user = "user payload", jsonObject = true))
            assertEquals("""{"bookList":"@css:.item"}""", jsonResult)
            val req0 = requests[0]
            assertEquals("gpt-5", req0["model"].asString)
            assertEquals("sys prompt", req0["instructions"].asString)
            assertEquals("user payload", req0["input"].asString)
            assertEquals(2048, req0["max_output_tokens"].asInt)
            assertEquals("medium", req0.getAsJsonObject("reasoning")["effort"].asString)
            assertEquals("json_object", req0.getAsJsonObject("text").getAsJsonObject("format")["type"].asString)
            assertNull(req0["temperature"])

            mode = "sse"
            val progress = CopyOnWriteArrayList<AiStreamProgress>()
            val sseResult = client.complete(config.copy(stream = true), AiPrompt(system = "sys", user = "usr", jsonObject = true)) { progress += it }
            assertEquals("""{"name":"@css:a@text"}""", sseResult)
            assertTrue(progress.any { it.phase == "reasoning" })
            assertTrue(progress.any { it.phase == "output" && it.outputChars > 0 })

            mode = "incomplete"
            val incErr = assertFailsWith<BadRequestException> { client.complete(config.copy(stream = true), AiPrompt(user = "usr")) }.message.orEmpty()
            assertTrue(incErr.contains("推理内容") && incErr.contains("截断"))

            mode = "failed"
            val failErr = assertFailsWith<BadRequestException> { client.complete(config.copy(stream = true), AiPrompt(user = "usr")) }.message.orEmpty()
            assertTrue(failErr.contains("rate limited"))
        } finally { server.stop(0) }
    }

    @Test
    fun unsupportedJsonFormat400FallsBackAndEndpointUrlsNormalize() = runBlocking {
        val client = AiChatClient()
        assertEquals("https://api.example.com/v1/responses", client.endpointUrl("https://api.example.com/v1", "/responses"))
        assertEquals("https://api.example.com/v1/responses", client.endpointUrl("https://api.example.com/v1/responses", "/responses"))
        assertEquals("https://api.example.com/v1/models", client.modelsEndpointUrl("https://api.example.com/v1/responses"))
        assertEquals("https://api.example.com/v1/models", client.modelsEndpointUrl("https://api.example.com/v1/chat/completions"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seenFormatFlags = CopyOnWriteArrayList<Boolean>()
        server.createContext("/chat/completions") { exchange ->
            val req = JsonParser.parseString(exchange.requestBody.bufferedReader().readText()).asJsonObject
            val hasFmt = req.has("response_format")
            seenFormatFlags += hasFmt
            if (hasFmt) {
                val err = """{"error":{"message":"unsupported parameter: response_format"}}""".toByteArray()
                exchange.sendResponseHeaders(400, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
            } else {
                val ok = GSON.toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to """{"bookList":".ok"}"""))))).toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }
            }
            exchange.close()
        }
        server.start()
        try {
            val config = AiModelInput(baseUrl = "http://127.0.0.1:${server.address.port}", model = "legacy", apiKey = "k", stream = false)
            assertEquals("""{"bookList":".ok"}""", client.complete(config, AiPrompt(user = "return JSON", jsonObject = true)))
            assertEquals(listOf(true, false), seenFormatFlags.toList())
        } finally { server.stop(0) }
    }
}
