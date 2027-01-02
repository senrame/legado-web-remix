package io.legado.web.service.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.security.NetworkGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AiPrompt(
    val system: String? = null,
    val user: String,
    val jsonObject: Boolean = false,
)

data class AiStreamProgress(
    val phase: String,
    val outputChars: Int,
    val reasoningChars: Int,
    val preview: String,
)

class AiChatClient {
    companion object {
        private const val MAX_JSON_BYTES = 262_144
        private const val MAX_STREAM_WIRE_BYTES = 2 * 1024 * 1024
        private const val MAX_OUTPUT_CHARS = 128_000
        private const val MAX_REASONING_CHARS = 256_000
        private const val PROGRESS_INTERVAL_MS = 250L
        private const val PREVIEW_CHARS = 240
    }

    private val baseClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .socketFactory(NetworkGuard.socketFactory)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    private val syncClient = baseClient.newBuilder()
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .build()

    private val streamClient = baseClient.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()

    suspend fun complete(config: AiModelInput, prompt: String): String =
        complete(config, AiPrompt(user = prompt))

    suspend fun complete(
        config: AiModelInput,
        prompt: AiPrompt,
        onProgress: (suspend (AiStreamProgress) -> Unit)? = null,
    ): String {
        val format = config.resolvedApiFormat
        val streaming = config.resolvedStream
        return try {
            sendCompletion(config, prompt, format, streaming, useJsonFormat = prompt.jsonObject, onProgress = onProgress)
        } catch (e: BadRequestException) {
            if (prompt.jsonObject && shouldFallbackWithoutJsonFormat(e.message.orEmpty())) {
                sendCompletion(config, prompt, format, streaming, useJsonFormat = false, onProgress = onProgress)
            } else {
                throw e
            }
        }
    }

    private suspend fun sendCompletion(
        config: AiModelInput,
        prompt: AiPrompt,
        format: AiApiFormat,
        streaming: Boolean,
        useJsonFormat: Boolean,
        onProgress: (suspend (AiStreamProgress) -> Unit)?,
    ): String {
        val (url, payload) = when (format) {
            AiApiFormat.CHAT_COMPLETIONS -> endpointUrl(config.baseUrl, "/chat/completions") to buildChatPayload(config, prompt, streaming, useJsonFormat)
            AiApiFormat.RESPONSES -> endpointUrl(config.baseUrl, "/responses") to buildResponsesPayload(config, prompt, streaming, useJsonFormat)
        }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .apply { if (streaming) header("Accept", "text/event-stream, application/json") }
            .post(GSON.toJson(payload).toRequestBody("application/json".toMediaType()))
            .build()
        val call = (if (streaming) streamClient else syncClient).newCall(request)
        val response = awaitResponse(call)
        return readCompletionResponse(call, response, config.apiKey, format, streaming, onProgress)
    }

    private fun buildChatPayload(
        config: AiModelInput,
        prompt: AiPrompt,
        streaming: Boolean,
        useJsonFormat: Boolean,
    ): Map<String, Any> {
        val messages = buildList {
            if (!prompt.system.isNullOrBlank()) add(mapOf("role" to "system", "content" to prompt.system))
            add(mapOf("role" to "user", "content" to prompt.user))
        }
        return linkedMapOf<String, Any>(
            "model" to config.model,
            "messages" to messages,
            "stream" to streaming,
        ).apply {
            config.temperature?.let { this["temperature"] = it }
            config.maxTokens?.let { this["max_tokens"] = it }
            config.resolvedReasoningEffort?.let { this["reasoning_effort"] = it }
            if (useJsonFormat) this["response_format"] = mapOf("type" to "json_object")
        }
    }

    private fun buildResponsesPayload(
        config: AiModelInput,
        prompt: AiPrompt,
        streaming: Boolean,
        useJsonFormat: Boolean,
    ): Map<String, Any> = linkedMapOf<String, Any>(
        "model" to config.model,
        "input" to prompt.user,
        "stream" to streaming,
        "store" to false,
    ).apply {
        if (!prompt.system.isNullOrBlank()) this["instructions"] = prompt.system
        config.temperature?.let { this["temperature"] = it }
        config.maxTokens?.let { this["max_output_tokens"] = it }
        config.resolvedReasoningEffort?.let { this["reasoning"] = mapOf("effort" to it) }
        if (useJsonFormat) this["text"] = mapOf("format" to mapOf("type" to "json_object"))
    }

    suspend fun fetchModels(baseUrl: String, apiKey: String): List<String> {
        val request = Request.Builder()
            .url(modelsEndpointUrl(baseUrl))
            .header("Authorization", "Bearer $apiKey")
            .build()
        val call = syncClient.newCall(request)
        val response = awaitResponse(call)
        return parseModels(readTextBody(call, response, apiKey))
    }

    internal fun parseModels(text: String): List<String> {
        try {
            val data = JsonParser.parseString(text).asJsonObject["data"].asJsonArray
            return data.map { node ->
                val id = node.asJsonObject["id"]
                if (id == null || !id.isJsonPrimitive || !id.asJsonPrimitive.isString || id.asString.isBlank()) {
                    throw BadRequestException("AI 模型列表格式错误")
                }
                id.asString
            }.distinct().sorted().take(2000)
        } catch (e: BadRequestException) {
            throw e
        } catch (e: RuntimeException) {
            throw BadRequestException("AI 模型列表格式错误")
        }
    }

    internal fun endpointUrl(baseUrl: String, suffix: String): String {
        val trimmed = baseUrl.trimEnd('/')
        return if (trimmed.endsWith(suffix)) trimmed else trimmed + suffix
    }

    internal fun modelsEndpointUrl(baseUrl: String): String {
        val trimmed = baseUrl.trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/responses")
            .trimEnd('/')
        return "$trimmed/models"
    }

    private fun shouldFallbackWithoutJsonFormat(message: String): Boolean {
        if (!message.startsWith("AI 模型 HTTP 400") && !message.startsWith("AI 模型 HTTP 422")) return false
        val lower = message.lowercase()
        return lower.contains("response_format") || lower.contains("json_object") ||
            lower.contains("text.format") || lower.contains("unsupported") || lower.contains("unknown parameter")
    }

    private suspend fun awaitResponse(call: Call): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        BadRequestException(if (e is java.io.InterruptedIOException) "AI 模型请求超时" else "AI 模型请求失败"),
                    )
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!continuation.isActive) {
                    response.close()
                    return
                }
                continuation.resume(response)
            }
        })
    }

    private suspend fun readTextBody(call: Call, response: Response, apiKey: String): String = withContext(Dispatchers.IO) {
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            response.use {
                val bytes = it.body.byteStream().use { stream -> stream.readNBytes(MAX_JSON_BYTES + 1) }
                if (!it.isSuccessful) throw httpError(it.code, bytes, apiKey)
                if (bytes.size > MAX_JSON_BYTES) throw BadRequestException("AI 模型响应过大")
                String(bytes, Charsets.UTF_8)
            }
        } catch (e: BadRequestException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.InterruptedIOException) {
            currentCoroutineContext().ensureActive()
            throw BadRequestException("AI 模型请求超时")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw BadRequestException("AI 模型响应读取失败")
        } finally {
            cancelHandle.dispose()
        }
    }

    private suspend fun readCompletionResponse(
        call: Call,
        response: Response,
        apiKey: String,
        format: AiApiFormat,
        streaming: Boolean,
        onProgress: (suspend (AiStreamProgress) -> Unit)?,
    ): String = withContext(Dispatchers.IO) {
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            response.use { res ->
                if (!res.isSuccessful) {
                    val bytes = res.body.byteStream().use { it.readNBytes(MAX_JSON_BYTES + 1) }
                    throw httpError(res.code, bytes, apiKey)
                }
                val contentType = res.header("Content-Type").orEmpty().lowercase()
                val buffered = BufferedInputStream(res.body.byteStream(), 8192)
                val isSse = contentType.contains("text/event-stream") || (streaming && peekLooksLikeSse(buffered))
                if (!isSse) {
                    val bytes = buffered.readNBytes(MAX_JSON_BYTES + 1)
                    if (bytes.size > MAX_JSON_BYTES) throw BadRequestException("AI 模型响应过大")
                    val body = String(bytes, Charsets.UTF_8)
                    return@use when (format) {
                        AiApiFormat.CHAT_COMPLETIONS -> parseChatJson(body, apiKey)
                        AiApiFormat.RESPONSES -> parseResponsesJson(body, apiKey)
                    }
                }
                val reader = BufferedReader(InputStreamReader(buffered, Charsets.UTF_8))
                when (format) {
                    AiApiFormat.CHAT_COMPLETIONS -> readChatSse(reader, apiKey, onProgress)
                    AiApiFormat.RESPONSES -> readResponsesSse(reader, apiKey, onProgress)
                }
            }
        } catch (e: BadRequestException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.InterruptedIOException) {
            currentCoroutineContext().ensureActive()
            throw BadRequestException("AI 模型请求超时")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw BadRequestException("AI 模型响应读取失败")
        } finally {
            cancelHandle.dispose()
        }
    }

    private fun peekLooksLikeSse(stream: BufferedInputStream): Boolean {
        stream.mark(256)
        val probe = ByteArray(256)
        val n = stream.read(probe)
        stream.reset()
        if (n <= 0) return false
        val head = String(probe, 0, n, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return head.startsWith("data:") || head.startsWith("event:") || head.startsWith(":")
    }

    private fun httpError(code: Int, bytes: ByteArray, apiKey: String): BadRequestException {
        val raw = String(bytes, Charsets.UTF_8).let { body -> if (apiKey.isNotEmpty()) body.replace(apiKey, "[REDACTED]") else body }
        val snippet = AiRepairPayload.redact(raw).replace(Regex("[\\r\\n]+"), " ").take(200)
        return BadRequestException("AI 模型 HTTP $code：$snippet")
    }

    private fun redactProviderMessage(raw: String, apiKey: String): String {
        val stripped = if (apiKey.isNotEmpty()) raw.replace(apiKey, "[REDACTED]") else raw
        return AiRepairPayload.redact(stripped).replace(Regex("[\\r\\n]+"), " ").trim().take(200)
    }

    private fun extractErrorMessage(root: JsonObject, apiKey: String): String? {
        val err = root["error"]?.takeUnless { it.isJsonNull } ?: return null
        val raw = when {
            err.isJsonObject -> err.asJsonObject["message"]?.takeUnless { it.isJsonNull }?.asString ?: err.toString()
            err.isJsonPrimitive -> err.asString
            else -> err.toString()
        }
        return redactProviderMessage(raw, apiKey).ifBlank { "未知错误" }
    }

    internal fun parseChatJson(text: String, apiKey: String = ""): String {
        try {
            val root = JsonParser.parseString(text).asJsonObject
            extractErrorMessage(root, apiKey)?.let { throw BadRequestException("AI 模型错误：$it") }
            val choice = root["choices"].asJsonArray[0].asJsonObject
            val message = choice["message"].asJsonObject
            val content = extractTextContent(message["content"])
            val reasoning = message["reasoning_content"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                .ifBlank { message["reasoning"]?.takeUnless { it.isJsonNull }?.asString.orEmpty() }
            val finishReason = choice["finish_reason"]?.takeUnless { it.isJsonNull }?.asString
            return finalizeCompletion(content, reasoning.isNotBlank(), finishReason == "length", null)
        } catch (e: BadRequestException) {
            throw e
        } catch (e: RuntimeException) {
            throw BadRequestException("AI 模型响应格式错误")
        }
    }

    internal fun parseResponsesJson(text: String, apiKey: String = ""): String {
        try {
            val root = JsonParser.parseString(text).asJsonObject
            extractErrorMessage(root, apiKey)?.let { throw BadRequestException("AI 模型错误：$it") }
            val status = root["status"]?.takeUnless { it.isJsonNull }?.asString
            if (status == "failed") {
                val msg = extractErrorMessage(root, apiKey) ?: "响应失败"
                throw BadRequestException("AI 模型错误：$msg")
            }
            val parsed = extractResponsesOutput(root)
            val incompleteReason = if (status == "incomplete") {
                root["incomplete_details"]?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("reason")?.takeUnless { it.isJsonNull }?.asString ?: "incomplete"
            } else null
            return finalizeCompletion(
                content = parsed.text,
                sawReasoning = parsed.sawReasoning,
                truncated = incompleteReason in setOf("max_output_tokens", "max_tokens", "length"),
                refusalOrIncomplete = parsed.refusal?.let { "AI 模型拒绝回答：${redactProviderMessage(it, apiKey)}" }
                    ?: incompleteReason?.takeIf { it !in setOf("max_output_tokens", "max_tokens", "length") }?.let { "AI 模型响应未完成（$it）" },
            )
        } catch (e: BadRequestException) {
            throw e
        } catch (e: RuntimeException) {
            throw BadRequestException("AI 模型响应格式错误")
        }
    }

    private data class ResponsesExtracted(val text: String, val sawReasoning: Boolean, val refusal: String?)

    private fun extractResponsesOutput(root: JsonObject): ResponsesExtracted {
        val direct = root["output_text"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
        val output = root["output"]?.takeIf { it.isJsonArray }?.asJsonArray
        val textParts = StringBuilder()
        var sawReasoning = false
        var refusal: String? = null
        output?.forEach { itemNode ->
            val item = itemNode.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val type = item["type"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            if (type == "reasoning") {
                sawReasoning = true
                return@forEach
            }
            if (type == "message") {
                item["content"]?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { partNode ->
                    val part = partNode.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                    when (part["type"]?.takeUnless { it.isJsonNull }?.asString) {
                        "output_text", "text" -> part["text"]?.takeUnless { it.isJsonNull }?.asString?.let { textParts.append(it) }
                        "refusal" -> refusal = part["refusal"]?.takeUnless { it.isJsonNull }?.asString ?: part["text"]?.takeUnless { it.isJsonNull }?.asString
                    }
                }
            }
        }
        val text = textParts.toString().ifBlank { direct }
        return ResponsesExtracted(text, sawReasoning, refusal)
    }

    private fun extractTextContent(node: JsonElement?): String {
        if (node == null || node.isJsonNull) return ""
        if (node.isJsonPrimitive) return node.asString
        if (node.isJsonArray) {
            return node.asJsonArray.mapNotNull { item ->
                if (item.isJsonPrimitive) item.asString
                else if (item.isJsonObject) item.asJsonObject["text"]?.takeUnless { it.isJsonNull }?.asString
                else null
            }.joinToString("")
        }
        return ""
    }

    private suspend fun readChatSse(
        reader: BufferedReader,
        apiKey: String,
        onProgress: (suspend (AiStreamProgress) -> Unit)?,
    ): String {
        val output = StringBuilder()
        val reasoning = StringBuilder()
        var finishReason: String? = null
        var sawAnyEvent = false
        var lastEmitAt = 0L
        var lastPhase = ""
        readSseFrames(reader) { _, data ->
            if (data == "[DONE]") return@readSseFrames false
            val root = try {
                JsonParser.parseString(data).asJsonObject
            } catch (e: RuntimeException) {
                throw BadRequestException("AI 模型流式响应格式错误")
            }
            sawAnyEvent = true
            extractErrorMessage(root, apiKey)?.let { throw BadRequestException("AI 模型错误：$it") }
            val choices = root["choices"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return@readSseFrames true
            if (choices.size() == 0) return@readSseFrames true
            val choice = choices[0].takeIf { it.isJsonObject }?.asJsonObject ?: return@readSseFrames true
            choice["finish_reason"]?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }?.let { finishReason = it }
            val delta = choice["delta"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?: choice["message"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return@readSseFrames true
            val deltaReasoning = delta["reasoning_content"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                .ifBlank { delta["reasoning"]?.takeUnless { it.isJsonNull }?.asString.orEmpty() }
            val deltaContent = extractTextContent(delta["content"])
            if (deltaReasoning.isNotEmpty()) {
                appendBounded(reasoning, deltaReasoning, MAX_REASONING_CHARS, "AI 模型推理输出过大")
            }
            if (deltaContent.isNotEmpty()) {
                appendBounded(output, deltaContent, MAX_OUTPUT_CHARS, "AI 模型响应过大")
            }
            val phase = when {
                deltaContent.isNotEmpty() -> "output"
                deltaReasoning.isNotEmpty() -> "reasoning"
                else -> ""
            }
            if (phase.isNotEmpty() && onProgress != null) {
                val now = System.currentTimeMillis()
                if (phase != lastPhase || now - lastEmitAt >= PROGRESS_INTERVAL_MS) {
                    lastPhase = phase
                    lastEmitAt = now
                    val previewSource = if (phase == "output") output else reasoning
                    onProgress(AiStreamProgress(phase, output.length, reasoning.length, safePreview(previewSource, apiKey)))
                }
            }
            true
        }
        if (!sawAnyEvent) throw BadRequestException("AI 模型返回内容为空")
        if (onProgress != null && (output.isNotEmpty() || reasoning.isNotEmpty())) {
            val phase = if (output.isNotEmpty()) "output" else "reasoning"
            val previewSource = if (output.isNotEmpty()) output else reasoning
            onProgress(AiStreamProgress(phase, output.length, reasoning.length, safePreview(previewSource, apiKey)))
        }
        return finalizeCompletion(output.toString(), reasoning.isNotEmpty(), finishReason == "length", null)
    }

    private suspend fun readResponsesSse(
        reader: BufferedReader,
        apiKey: String,
        onProgress: (suspend (AiStreamProgress) -> Unit)?,
    ): String {
        val output = StringBuilder()
        val reasoning = StringBuilder()
        var sawReasoning = false
        var sawAnyEvent = false
        var incompleteReason: String? = null
        var refusal: String? = null
        var lastEmitAt = 0L
        var lastPhase = ""
        readSseFrames(reader) { eventName, data ->
            if (data == "[DONE]") return@readSseFrames false
            val root = try {
                JsonParser.parseString(data).asJsonObject
            } catch (e: RuntimeException) {
                throw BadRequestException("AI 模型流式响应格式错误")
            }
            sawAnyEvent = true
            val type = root["type"]?.takeUnless { it.isJsonNull }?.asString ?: eventName.orEmpty()
            var progressPhase = ""
            when (type) {
                "response.output_text.delta" -> {
                    val delta = root["delta"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                    if (delta.isNotEmpty()) {
                        appendBounded(output, delta, MAX_OUTPUT_CHARS, "AI 模型响应过大")
                        progressPhase = "output"
                    }
                }
                "response.output_text.done" -> {
                    if (output.isEmpty()) {
                        val full = root["text"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                        if (full.isNotEmpty()) {
                            appendBounded(output, full, MAX_OUTPUT_CHARS, "AI 模型响应过大")
                            progressPhase = "output"
                        }
                    }
                }
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta", "response.reasoning.delta" -> {
                    sawReasoning = true
                    val delta = root["delta"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                    if (delta.isNotEmpty()) {
                        appendBounded(reasoning, delta, MAX_REASONING_CHARS, "AI 模型推理输出过大")
                    }
                    progressPhase = "reasoning"
                }
                "response.output_item.added" -> {
                    val itemType = root["item"]?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("type")?.takeUnless { it.isJsonNull }?.asString
                    if (itemType == "reasoning") {
                        sawReasoning = true
                        progressPhase = "reasoning"
                    }
                }
                "response.refusal.delta" -> {
                    val delta = root["delta"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                    if (delta.isNotEmpty()) refusal = (refusal.orEmpty() + delta).take(300)
                }
                "response.refusal.done" -> {
                    root["refusal"]?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }?.let { refusal = it.take(300) }
                }
                "response.completed" -> {
                    val resp = root["response"]?.takeIf { it.isJsonObject }?.asJsonObject
                    if (resp != null) {
                        val extracted = extractResponsesOutput(resp)
                        if (output.isEmpty() && extracted.text.isNotEmpty()) {
                            appendBounded(output, extracted.text, MAX_OUTPUT_CHARS, "AI 模型响应过大")
                        }
                        if (extracted.sawReasoning) sawReasoning = true
                        if (refusal == null && extracted.refusal != null) refusal = extracted.refusal
                    }
                }
                "response.incomplete" -> {
                    val resp = root["response"]?.takeIf { it.isJsonObject }?.asJsonObject
                    if (resp != null) {
                        val extracted = extractResponsesOutput(resp)
                        if (output.isEmpty() && extracted.text.isNotEmpty()) {
                            appendBounded(output, extracted.text, MAX_OUTPUT_CHARS, "AI 模型响应过大")
                        }
                        if (extracted.sawReasoning) sawReasoning = true
                        incompleteReason = resp["incomplete_details"]?.takeIf { it.isJsonObject }?.asJsonObject
                            ?.get("reason")?.takeUnless { it.isJsonNull }?.asString ?: "incomplete"
                    } else {
                        incompleteReason = "incomplete"
                    }
                }
                "response.failed" -> {
                    val resp = root["response"]?.takeIf { it.isJsonObject }?.asJsonObject
                    val msg = resp?.let { extractErrorMessage(it, apiKey) } ?: extractErrorMessage(root, apiKey) ?: "响应失败"
                    throw BadRequestException("AI 模型错误：$msg")
                }
                "error" -> {
                    val msg = extractErrorMessage(root, apiKey)
                        ?: root["message"]?.takeUnless { it.isJsonNull }?.asString?.let { redactProviderMessage(it, apiKey) }
                        ?: "流式响应错误"
                    throw BadRequestException("AI 模型错误：$msg")
                }
                else -> {
                    extractErrorMessage(root, apiKey)?.let { throw BadRequestException("AI 模型错误：$it") }
                }
            }
            if (progressPhase.isNotEmpty() && onProgress != null) {
                val now = System.currentTimeMillis()
                if (progressPhase != lastPhase || now - lastEmitAt >= PROGRESS_INTERVAL_MS) {
                    lastPhase = progressPhase
                    lastEmitAt = now
                    val previewSource = if (progressPhase == "output") output else reasoning
                    onProgress(AiStreamProgress(progressPhase, output.length, reasoning.length, safePreview(previewSource, apiKey)))
                }
            }
            true
        }
        if (!sawAnyEvent) throw BadRequestException("AI 模型返回内容为空")
        if (onProgress != null && (output.isNotEmpty() || reasoning.isNotEmpty())) {
            val phase = if (output.isNotEmpty()) "output" else "reasoning"
            val previewSource = if (output.isNotEmpty()) output else reasoning
            onProgress(AiStreamProgress(phase, output.length, reasoning.length, safePreview(previewSource, apiKey)))
        }
        return finalizeCompletion(
            content = output.toString(),
            sawReasoning = sawReasoning || reasoning.isNotEmpty(),
            truncated = incompleteReason in setOf("max_output_tokens", "max_tokens", "length"),
            refusalOrIncomplete = refusal?.let { "AI 模型拒绝回答：${redactProviderMessage(it, apiKey)}" }
                ?: incompleteReason?.takeIf { it !in setOf("max_output_tokens", "max_tokens", "length") }?.let { "AI 模型响应未完成（$it）" },
        )
    }

    private suspend fun readSseFrames(
        reader: BufferedReader,
        onEvent: suspend (event: String?, data: String) -> Boolean,
    ) {
        var eventName: String? = null
        val dataLines = mutableListOf<String>()
        var wireBytes = 0
        suspend fun flush(): Boolean {
            if (dataLines.isEmpty()) {
                eventName = null
                return true
            }
            val payload = dataLines.joinToString("\n").trim()
            val name = eventName
            dataLines.clear()
            eventName = null
            if (payload.isEmpty()) return true
            return onEvent(name, payload)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = reader.readLine() ?: break
            wireBytes += rawLine.length + 1
            if (wireBytes > MAX_STREAM_WIRE_BYTES) throw BadRequestException("AI 模型流式响应过大")
            val line = rawLine.removeSuffix("\r")
            when {
                line.isEmpty() -> if (!flush()) return
                line.startsWith(":") -> continue
                line.startsWith("event:") -> eventName = line.substring(6).trim()
                line.startsWith("data:") -> {
                    val value = line.substring(5).let { if (it.startsWith(" ")) it.substring(1) else it }
                    if (dataLines.isNotEmpty() && (value == "[DONE]" || (dataLines.size == 1 &&
                            dataLines[0].trimStart().startsWith("{") && dataLines[0].trimEnd().endsWith("}") &&
                            value.trimStart().startsWith("{")))) {
                        if (!flush()) return
                    }
                    dataLines.add(value)
                }
            }
        }
        flush()
    }

    private fun appendBounded(target: StringBuilder, chunk: String, maxChars: Int, errorMessage: String) {
        if (target.length + chunk.length > maxChars) throw BadRequestException(errorMessage)
        target.append(chunk)
    }

    private fun safePreview(source: StringBuilder, apiKey: String): String {
        if (source.isEmpty()) return ""
        val tail = if (source.length > PREVIEW_CHARS) source.substring(source.length - PREVIEW_CHARS) else source.toString()
        val stripped = if (apiKey.isNotEmpty()) tail.replace(apiKey, "[REDACTED]") else tail
        return AiRepairPayload.redact(stripped).trim()
    }

    private fun finalizeCompletion(
        content: String,
        sawReasoning: Boolean,
        truncated: Boolean,
        refusalOrIncomplete: String?,
    ): String {
        if (truncated) {
            val reasoningOnly = content.isBlank() && sawReasoning
            throw BadRequestException(
                if (reasoningOnly) "模型只返回了推理内容，没有给出结果（可调大最大令牌数或换非推理模型）；输出被最大令牌数截断"
                else "AI 模型输出被最大令牌数截断，请调大最大令牌数",
            )
        }
        if (!refusalOrIncomplete.isNullOrBlank()) throw BadRequestException(refusalOrIncomplete)
        if (content.isBlank()) {
            if (sawReasoning) {
                throw BadRequestException("模型只返回了推理内容，没有给出结果（可调大最大令牌数或换非推理模型）")
            }
            throw BadRequestException("AI 模型返回内容为空")
        }
        return content
    }
}
