package io.legado.web.service.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.RuleAnalyzer
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.security.ScriptUrls
import org.jsoup.Jsoup
import java.io.StringReader

enum class RepairStage(val rule: String, val fields: Set<String>) {
    search("ruleSearch", setOf("bookList", "name", "author", "intro", "kind", "lastChapter", "updateTime", "bookUrl", "coverUrl", "wordCount")),
    bookInfo("ruleBookInfo", setOf("init", "name", "author", "intro", "kind", "lastChapter", "updateTime", "coverUrl", "tocUrl", "wordCount", "canReName", "downloadUrls")),
    toc("ruleToc", setOf("preUpdateJs", "chapterList", "chapterName", "chapterUrl", "formatJs", "isVolume", "isVip", "isPay", "updateTime", "nextTocUrl")),
    content("ruleContent", setOf("content", "subContent", "title", "nextContentUrl", "webJs", "sourceRegex", "replaceRegex", "imageStyle", "imageDecode", "payAction", "callBackJs", "contentBatch")),
    explore("ruleExplore", search.fields),
    ;
    val label: String get() = when (this) { search -> "搜索"; bookInfo -> "详情"; toc -> "目录"; content -> "正文"; explore -> "发现" }
}

data class RepairDiff(val field: String, val old: String?, val new: String?, val javascript: Boolean)

internal enum class NoRepairPatch(val message: String) {
    noResults("当前关键词没有搜索结果，请换一个测试书名后重试。"),
    wrongPage("当前响应不是预期页面，请核对书源的请求入口或上一步生成的链接。"),
    insufficientEvidence("当前响应不足以确定规则改法，未生成补丁。"),
}

object AiRepairPayload {
    const val PAGE_LIMIT = 30000
    const val PROMPT_LIMIT = 60000
    private val COMPACT_GSON = com.google.gson.GsonBuilder().disableHtmlEscaping().create()
    private val credentials = Regex("(?i)(authorization|proxy-authorization|cookie|set-cookie|api[-_]?key|access[-_]?token|password|secret|loginUrl)")
    private val sensitiveHidden = Regex("(?i)(token|csrf|xsrf|nonce|sign|verify|captcha|secret|auth|session|key|pass|hash|ticket|uid|cookie|salt)")
    private val executableRule = Regex("(?i)@(?:web)?js:|<js>|\\{\\{|javascript:|^\\s*<|[,，]\\s*\\{")
    private val executableSearchTemplate = Regex("(?i:@(?:web)?js:|<js>|javascript:)|\\{\\{(?!key\\}\\}|page\\}\\})")
    private val headerValue = Regex("(?i)([\\\"']?(?:authorization|proxy-authorization|cookie|set-cookie|x-api-key|api[-_]?key|access[-_]?token|password|secret)[\\\"']?\\s*[:=]\\s*)([\\\"'][^\\\"']*[\\\"']|[^,;\\r\\n}]+)")

    fun redact(text: String): String = Regex("(?i)\\bBearer\\s+[^\\s\"',;}]+|\\bsk-[A-Za-z0-9_-]+").replace(
        headerValue.replace(text) { it.groupValues[1] + "[REDACTED]" }, "[REDACTED]")

    fun extractObject(response: String): String {
        if (response.length > 60000) throw BadRequestException("AI 补丁过大")
        val start = response.indexOf('{')
        if (start < 0 || response.trimStart().startsWith('[')) throw BadRequestException("AI 补丁不是有效 JSON 对象")
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until response.length) {
            val c = response[i]
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        if (response.substring(i + 1).contains('{')) throw BadRequestException("AI 补丁包含多余内容")
                        return response.substring(start, i + 1)
                    }
                }
            }
        }
        throw BadRequestException("AI 补丁不是有效 JSON 对象")
    }

    private fun cleanJson(node: JsonElement): JsonElement {
        if (node.isJsonObject) {
            val result = JsonObject()
            node.asJsonObject.entrySet().forEach { (key, value) ->
                if (!credentials.containsMatchIn(key)) result.add(key, cleanJson(value))
            }
            return result
        }
        if (node.isJsonArray) return JsonArray().also { result -> node.asJsonArray.forEach { result.add(cleanJson(it)) } }
        return if (node.isJsonPrimitive && node.asJsonPrimitive.isString) JsonPrimitive(redact(node.asString)) else node
    }

    fun excerpt(body: String, preserveForms: Boolean = false): String {
        val trimmed = body.trimStart()
        val cleaned = if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
            try { cleanJson(JsonParser.parseString(body)).toString() } catch (e: com.google.gson.JsonParseException) { redact(body) }
        } else {
            val doc = Jsoup.parse(body)
            doc.select(if (preserveForms) "script,style,noscript,meta,link,input[type=password]" else "script,style,noscript,form,input,meta,link").remove()
            if (preserveForms) {
                doc.select("input").forEach { input ->
                    val type = input.attr("type").trim().lowercase()
                    val name = input.attr("name").trim()
                    if (type == "hidden") {
                        val value = input.attr("value")
                        if (name.isEmpty() || sensitiveHidden.containsMatchIn(name) || credentials.containsMatchIn(value) || value.length > 32) {
                            input.remove()
                        }
                    } else {
                        input.removeAttr("value")
                    }
                }
            }
            doc.allElements.forEach { element ->
                element.attributes().asList().forEach { attr ->
                    if (credentials.containsMatchIn(attr.key) || credentials.containsMatchIn(attr.value)) element.removeAttr(attr.key)
                }
            }
            val discovery = if (preserveForms) doc.select("form, a[href]").filter {
                it.tagName() == "form" || it.text().contains("搜索") || it.attr("aria-label").contains("搜索") || it.attr("title").contains("搜索")
            }.joinToString("\n") { it.outerHtml() } else ""
            redact(discovery + doc.body().html())
        }
        return cleaned.take(PAGE_LIMIT)
    }

    internal fun hasSearchForm(html: String): Boolean {
        if (html.isBlank() || !html.contains("<form", ignoreCase = true)) return false
        return runCatching {
            val doc = Jsoup.parse(html)
            doc.select("form").any { form ->
                val inputs = form.select("input, textarea")
                val hasEditableInput = inputs.any { input ->
                    val type = input.attr("type").trim().lowercase()
                    type.isEmpty() || type in setOf("text", "search")
                }
                val formText = (form.attr("action") + " " + form.attr("id") + " " + form.className() + " " + form.text()).lowercase()
                hasEditableInput && !formText.contains("login") && !formText.contains("登录") && !formText.contains("注册")
            }
        }.getOrDefault(false)
    }

    fun allowSearchUrlPatch(stage: RepairStage, evidence: RepairEvidence): Boolean =
        stage == RepairStage.search && (
            evidence.errorType == "http" ||
                (evidence.errorType == "search-landing" && hasSearchForm(evidence.page)) ||
                AiRuleLinter.hasEncodingSignal(evidence) ||
                (evidence.hits["search.book"] ?: 0) == 0
            )

    fun promptPair(stage: RepairStage, source: BookSource, evidence: RepairEvidence): AiPrompt {
        val all = GSON.toJsonTree(source).asJsonObject
        val inherited = stage == RepairStage.explore && source.ruleExplore?.bookList.isNullOrBlank()
        val rules = all.getAsJsonObject(if (inherited) RepairStage.search.rule else stage.rule) ?: JsonObject()
        val current = JsonObject()
        stage.fields.forEach { field -> rules[field]?.let {
            current.add(field, if (it.isJsonPrimitive && it.asJsonPrimitive.isString) JsonPrimitive(redact(it.asString)) else it)
        } }
        val allowSearchUrl = allowSearchUrlPatch(stage, evidence)
        val allowedFields = if (allowSearchUrl) stage.fields + "searchUrl" else stage.fields
        val preserveForms = stage == RepairStage.search && evidence.errorType == "search-landing" && hasSearchForm(evidence.page)
        val rawPage = evidence.page.ifBlank {
            evidence.requests.lastOrNull { it.stage == stage }?.body.orEmpty()
        }
        val stageRequests = evidence.requests.filter { it.stage == stage }.takeLast(4).map { it.copy(body = "") }
        val redactedError = redact(evidence.error).take(2000)
        val redactedPreviousError = evidence.previousPatchError?.let { mapOf("status" to "invalid", "reason" to redact(it).take(1000)) }
        val stageSyntax = syntaxChecks(source).filterKeys {
            it.startsWith((if (inherited) RepairStage.search.rule else stage.rule) + ".") ||
                (allowSearchUrl && it == "searchUrl")
        }
        val stageGuide = when (stage) {
            RepairStage.search -> "Use actual keyword-result rows for bookList. Extract name and bookUrl relative to each row; do not capture recommendations or discovery results. Distinguish a page explicitly reporting no results from a result list your selector missed."
            RepairStage.bookInfo -> "Check that the URL and title identify the intended book. Extract tocUrl only from an observed directory link; do not invent a separate directory URL when the detail page contains the catalog."
            RepairStage.toc -> "Select repeated chapter rows and extract chapterName and chapterUrl relative to each row. Do not catch nearby recommendations or navigation. Only set nextTocUrl for a verified next catalog page."
            RepairStage.content -> "Select the chapter's content container and use @html to retain paragraph breaks. Do not select the whole page to make content non-empty. Avoid broad cleanup regexes that could remove chapter text."
            RepairStage.explore -> "Use the selected discovery category response, not keyword search or a redirect to the homepage. Select actual repeated books with relative name and bookUrl rules. Patch ruleExplore only. If discovery inherits the search rules, include a non-empty bookList to make the discovery rules take effect."
        }
        fun buildPayload(pageSample: String): String = COMPACT_GSON.toJson(linkedMapOf(
            "stage" to stage.name,
            "website" to redact(source.bookSourceUrl),
            "searchUrl" to redact(source.searchUrl.orEmpty()),
            "previousPatch" to redactedPreviousError,
            "allowedFields" to allowedFields,
            "rules" to current,
            "error" to redactedError,
            "page" to pageSample,
            "requests" to stageRequests,
            "errorType" to evidence.errorType,
            "hits" to evidence.hits,
            "samples" to evidence.samples.takeIf { it.isNotEmpty() },
            "diagnostics" to evidence.diagnostics.takeIf { it.isNotEmpty() },
            "syntax" to stageSyntax,
        ))
        fun buildUser(pageSample: String): String {
            val hints = AiRuleLinter.dynamicHints(stage, source, evidence, pageSample, allowSearchUrl)
            return buildString {
                append(stageGuide)
                if (hints.isNotEmpty()) {
                    append('\n')
                    append(hints.joinToString("\n"))
                }
                append('\n')
                append(buildPayload(pageSample))
            }
        }
        val system = AiRuleLinter.REPAIR_SYSTEM_PROMPT
        val emptyUserLen = buildUser("").length
        val baseTotal = system.length + emptyUserLen + 1
        if (baseTotal > PROMPT_LIMIT) throw BadRequestException("AI 修复提示过大，请简化当前阶段规则")
        // 按实际非页面字段开销动态分配页面摘录预算，避免长 JS 规则与大目录页 JSON 转义叠加超限
        val initialBudget = (PROMPT_LIMIT - baseTotal - 1024).coerceAtMost(PAGE_LIMIT)
        var pageSample = if (initialBudget >= 1000 && rawPage.isNotBlank()) {
            AiPageExtractor.extract(rawPage, stage, preserveForms = preserveForms, limit = initialBudget)
        } else ""
        var user = buildUser(pageSample)
        var total = system.length + user.length + 1
        if (total > PROMPT_LIMIT && pageSample.isNotEmpty()) {
            val tightened = (pageSample.length - (total - PROMPT_LIMIT) - 512).coerceAtLeast(0)
            pageSample = if (tightened >= 1000) {
                AiPageExtractor.extract(rawPage, stage, preserveForms = preserveForms, limit = tightened)
            } else ""
            user = buildUser(pageSample)
            total = system.length + user.length + 1
        }
        if (total > PROMPT_LIMIT && pageSample.isNotEmpty()) {
            // 极端高转义密度时按字符二次收敛，确保始终落在 PROMPT_LIMIT 内
            val ratio = (PROMPT_LIMIT - baseTotal - 512).coerceAtLeast(0)
            pageSample = pageSample.take((ratio * 3) / 4)
            user = buildUser(pageSample)
            total = system.length + user.length + 1
        }
        if (total > PROMPT_LIMIT) throw BadRequestException("AI 修复提示过大，请简化当前阶段规则")
        return AiPrompt(system = system, user = user, jsonObject = true)
    }

    fun prompt(stage: RepairStage, source: BookSource, evidence: RepairEvidence): String =
        promptPair(stage, source, evidence).let { "${it.system}\n${it.user}" }

    private fun readPatch(response: String): JsonObject {
        if (response.length > 60000) throw BadRequestException("AI 补丁过大")
        val node = JsonObject()
        try {
            JsonReader(StringReader(extractObject(response))).use { reader ->
                reader.strictness = com.google.gson.Strictness.STRICT
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (node.has(key)) throw BadRequestException("AI 补丁包含重复或其他阶段字段")
                    when (reader.peek()) {
                        JsonToken.STRING -> node.addProperty(key, reader.nextString())
                        JsonToken.NULL -> { reader.nextNull(); node.add(key, JsonNull.INSTANCE) }
                        else -> throw BadRequestException("AI 补丁只能修改当前阶段的字符串规则")
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) throw BadRequestException("AI 补丁包含多余内容")
            }
        } catch (e: java.io.IOException) {
            throw BadRequestException("AI 补丁不是有效 JSON 对象")
        } catch (e: IllegalStateException) {
            throw BadRequestException("AI 补丁不是有效 JSON 对象")
        }
        if (node.size() == 0) throw BadRequestException("AI 补丁必须是非空对象")
        return node
    }

    internal sealed interface RepairReply {
        data class Patch(val source: BookSource) : RepairReply
        data class Declined(val reason: NoRepairPatch) : RepairReply
    }

    internal fun reply(stage: RepairStage, source: BookSource, response: String, allowSearchUrl: Boolean = false): RepairReply {
        val node = readPatch(response)
        if (node.keySet() == setOf("noPatch")) {
            val reason = NoRepairPatch.entries.firstOrNull { it.name == node["noPatch"].takeUnless(JsonElement::isJsonNull)?.asString }
                ?: throw BadRequestException("AI 未返回有效的修复结论")
            if (stage != RepairStage.search && reason == NoRepairPatch.noResults) throw BadRequestException("无结果仅适用于搜索阶段")
            return RepairReply.Declined(reason)
        }
        return RepairReply.Patch(applyPatch(stage, source, node, allowSearchUrl))
    }

    fun patch(stage: RepairStage, source: BookSource, response: String, allowSearchUrl: Boolean = false): BookSource =
        applyPatch(stage, source, readPatch(response), allowSearchUrl)

    private fun applyPatch(stage: RepairStage, source: BookSource, node: JsonObject, allowSearchUrl: Boolean): BookSource {
        val allowed = if (allowSearchUrl && stage == RepairStage.search) stage.fields + "searchUrl" else stage.fields
        if (!allowed.containsAll(node.keySet())) {
            val invalid = node.keySet() - allowed
            if ("summary" in invalid && stage == RepairStage.bookInfo) {
                throw BadRequestException("AI 补丁字段 summary 无效，详情简介字段应为 intro")
            }
            throw BadRequestException("AI 补丁包含重复或其他阶段字段")
        }
        val json = GSON.toJsonTree(source).asJsonObject
        val rules = if (stage == RepairStage.explore && source.ruleExplore?.bookList.isNullOrBlank()) {
            (json.getAsJsonObject(RepairStage.search.rule)?.deepCopy() ?: JsonObject()).also { json.add(stage.rule, it) }
        } else json.getAsJsonObject(stage.rule) ?: JsonObject().also { json.add(stage.rule, it) }
        node.entrySet().forEach { (key, value) ->
            if (key == "searchUrl") {
                if (value.isJsonNull || value.asString.isBlank()) throw BadRequestException("searchUrl 不能为空")
                AiRuleLinter.checkSearchUrl(value.asString)?.let { throw BadRequestException(it.message) }
                json.addProperty("searchUrl", value.asString)
            } else if (value.isJsonNull) {
                rules.remove(key)
            } else {
                rules.addProperty(key, value.asString)
            }
        }
        if (stage == RepairStage.explore && (rules["bookList"]?.asString.isNullOrBlank() ||
                source.ruleExplore?.bookList.isNullOrBlank() && !node.has("bookList"))) {
            throw BadRequestException("修复后的发现规则必须包含非空 bookList")
        }
        return GSON.fromJson(json, BookSource::class.java)
    }

    fun syntaxChecks(source: BookSource): Map<String, String> {
        val json = GSON.toJsonTree(source).asJsonObject
        val checks = linkedMapOf<String, String>()
        source.searchUrl?.takeIf { it.isNotBlank() }?.let { url ->
            AiRuleLinter.checkSearchUrl(url)?.let { checks["searchUrl"] = it.message }
        }
        RepairStage.entries.forEach { stage ->
            stage.fields.forEach fieldLoop@{ field ->
                val value = json.getAsJsonObject(stage.rule)?.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return@fieldLoop
                if (value.isBlank()) return@fieldLoop
                checks["${stage.rule}.$field"] = AiRuleLinter.checkSingleSyntax(field, value)
            }
        }
        return checks
    }

    private fun renderSearchTemplate(url: String, keyword: String): String =
        RuleAnalyzer(url).innerRule("{{", "}}") { if (it == "key") keyword else "1" }

    internal fun searchUrlNeedsConfirmation(url: String?, keyword: String = "sample"): Boolean {
        if (url == null) return false
        if (executableSearchTemplate.containsMatchIn(url)) return true
        return listOf("sample", keyword).distinct().any { key ->
            val rendered = renderSearchTemplate(url, key)
            ScriptUrls.hasOptionScript(rendered) || ScriptUrls.hasOptionScript(AnalyzeUrl.replacePageOptions(rendered, 1))
        }
    }

    fun diff(old: BookSource, new: BookSource, searchKeyword: String = "sample"): List<RepairDiff> {
        val before = GSON.toJsonTree(old).asJsonObject
        val after = GSON.toJsonTree(new).asJsonObject
        val searchUrl = if (old.searchUrl == new.searchUrl) emptyList() else listOf(
            RepairDiff("searchUrl", old.searchUrl, new.searchUrl, searchUrlNeedsConfirmation(new.searchUrl, searchKeyword))
        )
        return searchUrl + RepairStage.entries.flatMap { stage ->
            stage.fields.mapNotNull { field ->
                val a = before.getAsJsonObject(stage.rule)?.get(field)?.takeUnless { it.isJsonNull }?.asString
                val b = after.getAsJsonObject(stage.rule)?.get(field)?.takeUnless { it.isJsonNull }?.asString
                if (a == b) null else RepairDiff("${stage.rule}.$field", a, b,
                    b?.let { executableRule.containsMatchIn(it) || field.contains("js", true) || field in setOf("imageDecode", "payAction", "contentBatch") } == true)
            }
        }
    }

    internal fun ruleValues(stage: RepairStage, source: BookSource): List<String?> {
        val rules = GSON.toJsonTree(source).asJsonObject.getAsJsonObject(stage.rule)
        val stageFields = stage.fields.map { rules?.get(it)?.takeUnless(JsonElement::isJsonNull)?.asString }
        return if (stage == RepairStage.search) listOf(source.searchUrl) + stageFields else stageFields
    }
}

data class RepairHttpEvidence(val stage: RepairStage, val method: String, val url: String, val status: Int, val body: String,
    val declaredCharset: String?, val encoding: io.legado.app.help.http.EncodingEvidence? = null,
    val requestedUrl: String? = null, val redirectStatuses: List<Int> = emptyList())
data class RepairEvidence(val stage: RepairStage?, val error: String, val page: String,
    val requests: List<RepairHttpEvidence> = emptyList(), val errorType: String? = null,
    val hits: Map<String, Int> = emptyMap(), val previousPatchError: String? = null,
    val samples: Map<String, Any?> = emptyMap(), val diagnostics: List<String> = emptyList())
