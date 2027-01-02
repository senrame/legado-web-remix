package io.legado.web.service.ai

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.help.source.exploreKinds
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.UserPrincipal
import io.legado.web.engine.runEngine
import io.legado.web.service.SettingService
import io.legado.web.service.SourceService
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class AiRepairService(private val sources: SourceService, private val models: AiModelService, private val settings: SettingService = SettingService()) {
    private val tester = SourceStepTester()
    private val chat = AiChatClient()
    private data class Pending(val userId: Long, val request: RepairRequest, val original: String,
        val candidate: BookSource, val rounds: Map<RepairStage, Int>, val expires: Long)
    private val pending = ConcurrentHashMap<String, Pending>()
    private data class PendingCreate(val userId: Long, val request: CreateSourceRequest, val source: BookSource,
        val rounds: Map<RepairStage, Int>, val expires: Long)
    private val pendingCreates = ConcurrentHashMap<String, PendingCreate>()

    private suspend fun inspect(user: UserPrincipal, source: BookSource, keyword: String?, emit: suspend (Any) -> Unit,
        chapter: SourceStepTester.ChapterInput? = null, exploreUrl: String? = null, exploreFullChain: Boolean = false): SourceStepTester.Check = tester.inspect(
        user, source, keyword, chapter,
        { stage, activity, status -> emit(mapOf("type" to "activity", "stage" to stage.name, "activity" to activity.name, "status" to status)) },
        { emit(mapOf("type" to "progress", "phase" to "check", "stage" to it.name)) },
        exploreUrl,
        exploreFullChain,
    )

    private fun risks(user: UserPrincipal, diff: List<RepairDiff>) =
        AiRuleRisk.reasons(diff, user.isAdmin && settings.getBool(SettingService.AI_SIMPLE_SCRIPTS))

    private fun cannotRepair(evidence: RepairEvidence): Boolean {
        if (evidence.errorType in setOf("dns", "tls", "connection", "timeout", "blocked")) return true
        if (evidence.errorType == "search-landing") {
            return evidence.stage != RepairStage.search || !AiRepairPayload.hasSearchForm(evidence.page)
        }
        val status = evidence.requests.lastOrNull { it.stage == evidence.stage }?.status
        return evidence.errorType == "http" && status != null && (status == 429 || status in 500..599)
    }

    private fun modelProgressEmitter(stage: RepairStage, round: Int, emit: suspend (Any) -> Unit): suspend (AiStreamProgress) -> Unit = { p ->
        emit(linkedMapOf(
            "type" to "model-progress",
            "stage" to stage.name,
            "round" to round,
            "phase" to p.phase,
            "outputChars" to p.outputChars,
            "reasoningChars" to p.reasoningChars,
            "preview" to p.preview,
        ))
    }

    suspend fun authorize(user: UserPrincipal, sourceId: Long, modelId: Long): AiModelInput? {
        if (!sources.canAddSource(user)) throw ForbiddenException("没有 AI 修复权限")
        val source = sources.get(user, sourceId)
        if (source.ownerId != user.id && !user.isAdmin) throw ForbiddenException("只能修改自己的书源")
        if (source.source.isJsSource()) throw BadRequestException("AI 修复仅支持 Legado 3 JSON 规则书源")
        return if (modelId > 0) models.usable(user, modelId) else null
    }

    suspend fun repair(user: UserPrincipal, request: RepairRequest, emit: suspend (Any) -> Unit) = withTimeout(600_000) {
        val config = authorize(user, request.sourceId, request.modelId)
        val original = sources.get(user, request.sourceId).source
        val exploreUrl = when {
            request.exploreUrl != null -> {
                val url = request.exploreUrl
                val exists = runEngine(user.id, 30_000) {
                    original.exploreKinds().any { it.type == ExploreKind.Type.url && !it.title.startsWith("ERROR:") && it.url == url }
                }
                if (!exists || url.isBlank()) throw BadRequestException("请选择这个书源已配置的发现分类")
                url
            }
            original.searchUrl.isNullOrBlank() && !original.exploreUrl.isNullOrBlank() -> {
                runEngine(user.id, 30_000) {
                    original.exploreKinds().firstOrNull {
                        it.type == ExploreKind.Type.url && !it.title.startsWith("ERROR:") && !it.url.isNullOrBlank()
                    }?.url
                }
            }
            else -> null
        }
        val exploreFullChain = exploreUrl != null && (request.exploreFullChain || original.searchUrl.isNullOrBlank())
        var patched = GSON.fromJson(GSON.toJson(original), BookSource::class.java)
        val rounds = mutableMapOf<RepairStage, Int>()
        val searchKeyword = request.keyword?.trim()?.takeIf { it.isNotEmpty() } ?: "sample"
        request.confirmationToken?.let { token ->
            val candidate = pending[token] ?: throw BadRequestException("确认已过期，请重新修复")
            if (candidate.userId != user.id) throw ForbiddenException("只能确认自己的修复")
            if (candidate.expires < System.currentTimeMillis() || candidate.request != request.copy(confirmationToken = null) || candidate.original != GSON.toJson(original)) {
                throw BadRequestException("书源或修复请求已改变，请重新修复")
            }
            if (!pending.remove(token, candidate)) throw BadRequestException("确认已使用，请重新修复")
            patched = candidate.candidate
            rounds.putAll(candidate.rounds)
        }
        emit(mapOf("type" to "log", "message" to "检查当前书源"))
        var checked = inspect(user, patched, request.keyword, emit, exploreUrl = exploreUrl, exploreFullChain = exploreFullChain)
        var evidence = checked.evidence
        val tried = mutableMapOf<RepairStage, MutableSet<List<String?>>>()
        emit(mapOf("type" to "evidence", "evidence" to evidence.copy(page = AiRepairPayload.excerpt(evidence.page), error = AiRepairPayload.redact(evidence.error))))
        while (true) {
            val stage = evidence.stage ?: break
            if (config == null || cannotRepair(evidence)) {
                detectFailed(evidence, emit, config != null && evidence.errorType == "http")
                return@withTimeout
            }
            val round = (rounds[stage] ?: 0) + 1
            if (round > 3) throw BadRequestException("${stage.label}阶段 3 轮仍未通过：${AiRepairPayload.redact(evidence.error.substringAfterLast('\n')).take(300)}")
            rounds[stage] = round
            emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "请求修复规则"))
            // 模型请求失败（网络、HTTP 错误）直接终止；只有补丁格式错误或静态预检失败才重试
            emit(mapOf("type" to "progress", "phase" to "model", "stage" to stage.name, "round" to round))
            val allowSearchUrl = AiRepairPayload.allowSearchUrlPatch(stage, evidence)
            val response = chat.complete(
                config,
                AiRepairPayload.promptPair(stage, patched, evidence),
                modelProgressEmitter(stage, round, emit),
            )
            val reply = try {
                AiRepairPayload.reply(stage, patched, response, allowSearchUrl = allowSearchUrl)
            } catch (e: BadRequestException) {
                evidence = evidence.copy(error = evidence.error + "\n" + e.message, previousPatchError = e.message)
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "补丁无效，准备重试"))
                continue
            }
            val next = when (reply) {
                is AiRepairPayload.RepairReply.Patch -> reply.source
                is AiRepairPayload.RepairReply.Declined -> {
                    detectFailed(evidence, emit, declined = reply.reason)
                    return@withTimeout
                }
            }
            val diff = AiRepairPayload.diff(patched, next, searchKeyword)
            if (stage == RepairStage.search && evidence.errorType == "search-landing" && next.searchUrl == patched.searchUrl) {
                evidence = evidence.copy(previousPatchError = "搜索已重定向到首页，必须先修正 searchUrl，不要从首页推荐提取 bookList")
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "未修正搜索入口，准备重试"))
                continue
            }
            val seen = tried.getOrPut(stage) { hashSetOf(AiRepairPayload.ruleValues(stage, patched)) }
            if (diff.isEmpty() || !seen.add(AiRepairPayload.ruleValues(stage, next))) {
                evidence = evidence.copy(previousPatchError = "补丁与当前或已失败的规则相同")
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "补丁没有新改动，跳过重复校验"))
                continue
            }
            val lintErrors = AiRuleLinter.lintTouchedDiff(diff).filter { it.severity == AiRuleLinter.Severity.ERROR }
            if (lintErrors.isNotEmpty()) {
                val msg = lintErrors.joinToString("；") { it.message }
                evidence = evidence.copy(error = evidence.error + "\n" + msg, previousPatchError = msg)
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "规则预检未通过，准备重试"))
                continue
            }
            val risks = risks(user, diff)
            if (risks.isNotEmpty()) {
                val now = System.currentTimeMillis()
                pending.entries.removeIf { it.value.expires < now }
                if (pending.size >= 128) throw BadRequestException("待确认修复过多，请稍后重试")
                val token = UUID.randomUUID().toString()
                pending[token] = Pending(user.id, request.copy(confirmationToken = null), GSON.toJson(original), next, rounds.toMap(), now + 600_000)
                emit(mapOf("type" to "awaiting-confirmation", "source" to GSON.toJson(next),
                    "diff" to AiRepairPayload.diff(original, next, searchKeyword), "confirmationToken" to token, "risks" to risks))
                emit(mapOf("type" to "end"))
                return@withTimeout
            }
            val chapter = checked.chapter?.takeIf { stage == RepairStage.content && tester.canReuseChapter(next) }
            tried.keys.removeIf { it.ordinal > stage.ordinal }
            patched = next
            emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "重新校验规则"))
            checked = inspect(user, patched, request.keyword, emit, chapter, exploreUrl, exploreFullChain)
            // Reused inputs only screen failed candidates; a successful patch must pass all live stages.
            if (chapter != null && checked.evidence.stage == null) {
                checked = inspect(user, patched, request.keyword, emit, exploreUrl = exploreUrl, exploreFullChain = exploreFullChain)
            }
            evidence = checked.evidence.let {
                if (it.stage == stage) it.copy(previousPatchError = it.error) else it
            }
            emit(mapOf("type" to "evidence", "evidence" to evidence.copy(page = AiRepairPayload.excerpt(evidence.page), error = AiRepairPayload.redact(evidence.error))))
            emit(mapOf("type" to "log", "stage" to stage.name, "round" to round,
                "message" to if (evidence.stage == stage) "当前阶段仍未通过" else "当前阶段已通过"))
        }
        val changes = AiRepairPayload.diff(original, patched, searchKeyword)
        emit(mapOf("type" to "result", "source" to GSON.toJson(patched), "diff" to changes, "autoApplicable" to risks(user, changes).isEmpty()))
        emit(mapOf("type" to "end"))
    }

    suspend fun create(user: UserPrincipal, request: CreateSourceRequest, emit: suspend (Any) -> Unit) = withTimeout(600_000) {
        if (!sources.canAddSource(user)) throw ForbiddenException("没有新增书源权限")
        val config = models.usable(user, request.modelId)
        request.confirmationToken?.let { token ->
            val candidate = pendingCreates[token] ?: throw BadRequestException("确认已过期，请重新创建")
            if (candidate.userId != user.id) throw ForbiddenException("只能确认自己的候选书源")
            if (candidate.expires < System.currentTimeMillis() || candidate.request != request.copy(confirmationToken = null)) throw BadRequestException("创建请求已改变")
            if (!pendingCreates.remove(token, candidate)) throw BadRequestException("确认已使用")
            runCandidate(user, config, candidate.source, request, emit, candidate.rounds)
            return@withTimeout
        }
        val url = request.url.trim().toHttpUrlOrNull()
            ?: throw BadRequestException("请输入有效的网站网址")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null) throw BadRequestException("网站网址不能包含凭据或查询参数")
        if (request.keyword.isBlank()) throw BadRequestException("请输入测试书名")
        io.legado.web.security.NetworkGuard.checkHost(url.host)
        val page = fetchSite(url.toString(), user)
        emit(mapOf("type" to "log", "message" to "检查当前书源"))
        emit(mapOf("type" to "progress", "phase" to "model", "stage" to "search", "round" to 1))
        val createPrompt = AiPrompt(
            system = AiRuleLinter.CREATE_SYSTEM_PROMPT,
            user = "Website: $url\nPage:\n${AiPageExtractor.extract(page, RepairStage.search, preserveForms = true)}",
            jsonObject = true,
        )
        val response = chat.complete(config, createPrompt, modelProgressEmitter(RepairStage.search, 1, emit))
        val json = try { com.google.gson.stream.JsonReader(java.io.StringReader(AiRepairPayload.extractObject(response))).use {
            it.strictness = com.google.gson.Strictness.STRICT
            com.google.gson.JsonParser.parseReader(it).asJsonObject
        } } catch (e: RuntimeException) {
            throw BadRequestException("AI 未返回有效的书源 JSON")
        }
        if (json.keySet() != setOf("searchUrl", "ruleSearch") || !json["searchUrl"].isJsonPrimitive || !json["searchUrl"].asJsonPrimitive.isString || !json["ruleSearch"].isJsonObject) {
            throw BadRequestException("没有从网站页面识别到搜索入口，请提供带搜索表单的网址")
        }
        val searchUrl = json["searchUrl"].asString
        AiRuleLinter.checkSearchUrl(searchUrl)?.let { throw BadRequestException(it.message) }
        val candidate = BookSource(bookSourceUrl = url.toString(), bookSourceName = url.host, enabled = true)
        candidate.searchUrl = searchUrl
        val initial = AiRepairPayload.patch(RepairStage.search, candidate, json["ruleSearch"].toString())
        if (AiRepairPayload.searchUrlNeedsConfirmation(initial.searchUrl, request.keyword.trim()) || risks(user, AiRepairPayload.diff(candidate, initial, request.keyword.trim())).isNotEmpty()) {
            awaitCreateConfirmation(user, request, initial, emptyMap(), emit)
            return@withTimeout
        }
        // 候选书源只留在内存；复用修复流程逐阶段校验，确认保存之前不写入书源表。
        runCandidate(user, config, initial, request, emit)
    }

    private suspend fun fetchSite(url: String, user: UserPrincipal): String = runEngine(user.id, 30_000) {
        val source = BookSource(bookSourceUrl = url)
        val response = io.legado.app.model.analyzeRule.AnalyzeUrl(mUrl = url, source = source,
            coroutineContext = kotlin.coroutines.coroutineContext).getStrResponseAwait()
        if (io.legado.web.webview.ChallengeSolver.isChallenge(response.raw, response.body)) throw RepairChallengeException()
        if (!response.isSuccessful()) throw BadRequestException("网站 HTTP ${response.code()}")
        response.body.orEmpty()
    }

    private suspend fun awaitCreateConfirmation(user: UserPrincipal, request: CreateSourceRequest, source: BookSource,
        rounds: Map<RepairStage, Int>, emit: suspend (Any) -> Unit) {
        val now = System.currentTimeMillis()
        pendingCreates.entries.removeIf { it.value.expires < now }
        if (pendingCreates.size >= 128) throw BadRequestException("待确认候选过多")
        val token = UUID.randomUUID().toString()
        pendingCreates[token] = PendingCreate(user.id, request.copy(confirmationToken = null), source, rounds.toMap(), now + 600_000)
        val diff = AiRepairPayload.diff(BookSource(), source, request.keyword.trim())
        emit(mapOf("type" to "awaiting-confirmation", "source" to GSON.toJson(source),
            "diff" to diff, "confirmationToken" to token,
            "risks" to (risks(user, diff) + "候选书源包含需要确认的执行规则")))
        emit(mapOf("type" to "end"))
    }

    private suspend fun runCandidate(user: UserPrincipal, config: AiModelInput, initial: BookSource, request: CreateSourceRequest,
        emit: suspend (Any) -> Unit, priorRounds: Map<RepairStage, Int> = emptyMap()) {
        var source = initial
        val rounds = priorRounds.toMutableMap()
        val searchKeyword = request.keyword.trim().ifEmpty { "sample" }
        var checked = inspect(user, source, request.keyword, emit)
        var evidence = checked.evidence
        while (evidence.stage != null || listOf(RepairStage.bookInfo, RepairStage.toc, RepairStage.content).any { it !in rounds }) {
            emit(mapOf("type" to "evidence", "evidence" to evidence.copy(page = AiRepairPayload.excerpt(evidence.page), error = AiRepairPayload.redact(evidence.error))))
            val missing = listOf(RepairStage.bookInfo, RepairStage.toc, RepairStage.content).firstOrNull { it !in rounds }
            // 搜索失败先修搜索；其余阶段按 search -> bookInfo -> toc -> content 顺序补齐未生成的规则（避免跳过 bookInfo.tocUrl 导致目录阶段在详情页空转）
            val stage = when {
                evidence.stage == RepairStage.search -> RepairStage.search
                missing != null && (evidence.stage == null || missing.ordinal < evidence.stage!!.ordinal) -> missing
                else -> evidence.stage ?: missing ?: break
            }
            if (stage == evidence.stage && cannotRepair(evidence)) {
                detectFailed(evidence, emit, evidence.errorType == "http")
                return
            }
            val round = (rounds[stage] ?: 0) + 1
            if (round > 3) throw BadRequestException("${stage.label}阶段 3 轮仍未通过：${AiRepairPayload.redact(evidence.error.substringAfterLast('\n')).take(300)}")
            rounds[stage] = round
            emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "请求修复规则"))
            emit(mapOf("type" to "progress", "phase" to "model", "stage" to stage.name, "round" to round))
            val stageEvidence = if (stage == evidence.stage) {
                evidence
            } else {
                evidence.copy(
                    stage = stage,
                    page = checked.stagePages[stage].orEmpty().ifBlank { evidence.page },
                    error = "当前阶段尚未生成规则，请根据页面内容补充 ${stage.rule}",
                    errorType = null,
                )
            }
            val allowSearchUrl = AiRepairPayload.allowSearchUrlPatch(stage, stageEvidence)
            val response = chat.complete(
                config,
                AiRepairPayload.promptPair(stage, source, stageEvidence),
                modelProgressEmitter(stage, round, emit),
            )
            val reply = try { AiRepairPayload.reply(stage, source, response, allowSearchUrl = allowSearchUrl) } catch (e: BadRequestException) {
                evidence = evidence.copy(stage = stage, error = evidence.error + "\n" + e.message, previousPatchError = e.message)
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "补丁无效，准备重试"))
                continue
            }
            val next = when (reply) {
                is AiRepairPayload.RepairReply.Patch -> reply.source
                is AiRepairPayload.RepairReply.Declined -> {
                    detectFailed(evidence.copy(stage = stage), emit, declined = reply.reason)
                    return
                }
            }
            val stepDiff = AiRepairPayload.diff(source, next, searchKeyword)
            val lintErrors = AiRuleLinter.lintTouchedDiff(stepDiff).filter { it.severity == AiRuleLinter.Severity.ERROR }
            if (lintErrors.isNotEmpty()) {
                val msg = lintErrors.joinToString("；") { it.message }
                evidence = evidence.copy(stage = stage, error = evidence.error + "\n" + msg, previousPatchError = msg)
                emit(mapOf("type" to "log", "stage" to stage.name, "round" to round, "message" to "规则预检未通过，准备重试"))
                continue
            }
            if (risks(user, stepDiff).isNotEmpty()) {
                awaitCreateConfirmation(user, request, next, rounds, emit)
                return
            }
            source = next
            checked = inspect(user, source, request.keyword, emit)
            evidence = checked.evidence
        }
        emit(mapOf("type" to "evidence", "evidence" to evidence.copy(page = "")))
        emit(mapOf("type" to "result", "source" to GSON.toJson(source),
            "diff" to AiRepairPayload.diff(BookSource(), source, searchKeyword)))
        emit(mapOf("type" to "end"))
    }

    private suspend fun detectFailed(evidence: RepairEvidence, emit: suspend (Any) -> Unit, temporaryHttp: Boolean = false,
        declined: NoRepairPatch? = null) {
        emit(mapOf("type" to "detect-failed", "stage" to evidence.stage?.name,
            "error" to (declined?.message ?: AiRepairPayload.redact(evidence.error)), "errorType" to evidence.errorType,
            "reason" to declined?.name,
            "code" to when {
                declined != null -> "no-patch"
                evidence.errorType == "search-landing" -> "search-landing"
                evidence.errorType == "blocked" -> "needs-verification"
                temporaryHttp -> "temporary-http"
                else -> "detect-failed"
            }))
        emit(mapOf("type" to "end"))
    }
}

data class RepairRequest(val sourceId: Long = 0, val modelId: Long = 0, val keyword: String? = null,
    val confirmationToken: String? = null, val exploreUrl: String? = null, val exploreFullChain: Boolean = false)
data class CreateSourceRequest(val url: String = "", val keyword: String = "", val modelId: Long = 0, val confirmationToken: String? = null)
