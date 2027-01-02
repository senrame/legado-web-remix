package io.legado.web.service.ai

import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.TocEmptyException
import io.legado.app.help.engine.EngineContext
import io.legado.app.model.webBook.WebBook
import io.legado.web.auth.UserPrincipal
import io.legado.web.engine.runEngine
import io.legado.web.service.SourceCheckErrors
import io.legado.web.service.SourceCheckHttpException
import io.legado.web.service.SourceCheckService
import io.legado.web.webview.ChallengeSolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

class SourceStepTester {
    internal class ChapterInput(private val book: Book, private val chapter: BookChapter) {
        suspend fun read(source: BookSource): String = WebBook.getContentAwait(
            source, book.copy().also { it.tocHtml = book.tocHtml }, chapter.copy(), needSave = false,
        )
    }

    internal data class Check(
        val evidence: RepairEvidence,
        val chapter: ChapterInput?,
        val stagePages: Map<RepairStage, String> = emptyMap(),
    )

    suspend fun check(user: UserPrincipal, source: BookSource, keyword: String?, onStage: suspend (RepairStage) -> Unit = {}): RepairEvidence =
        inspect(user, source, keyword, null, { _, _, _ -> }, onStage).evidence

    internal suspend fun inspect(
        user: UserPrincipal, source: BookSource, keyword: String?, input: ChapterInput?,
        activity: suspend (RepairStage, EngineContext.RequestActivity, Int?) -> Unit,
        onStage: suspend (RepairStage) -> Unit,
        exploreUrl: String? = null,
        exploreFullChain: Boolean = false,
    ): Check {
        var stage = when {
            exploreUrl != null -> RepairStage.explore
            input != null -> RepairStage.content
            else -> RepairStage.search
        }
        var chapterInput = input
        var page = ""
        var hasRequestState = false
        var searchLandedOnHome = false
        val requests = mutableListOf<RepairHttpEvidence>()
        val hits = linkedMapOf<String, Int>()
        val samples = linkedMapOf<String, Any?>()
        val diagnostics = linkedSetOf<String>()
        val stagePages = linkedMapOf<RepairStage, String>()

        fun collectEncodingDiagnostics() {
            val stageReqs = requests.filter { it.stage == stage }
            if (stageReqs.any { req ->
                    val enc = req.encoding ?: return@any false
                    enc.malformedBytes || enc.replacementCharacters > 0 || enc.declarationConflict ||
                        (enc.selectedCharset.startsWith("gb", ignoreCase = true) && enc.specifiedCharset == null) ||
                        (enc.metaCharset?.startsWith("gb", ignoreCase = true) == true && enc.specifiedCharset == null)
                }) {
                diagnostics += "charset_gbk_or_mojibake"
            }
        }

        val context = EngineContext(user.id).apply {
            suppressUi = true
            onRequestActivity = { phase, status ->
                if (phase == EngineContext.RequestActivity.browser || phase == EngineContext.RequestActivity.verification) hasRequestState = true
                activity(stage, phase, status)
            }
            checkResponse = { response ->
                val request = response.raw.networkResponse?.request ?: response.raw.request
                if (request.method != "GET" || !request.header("Cookie").isNullOrBlank() || response.raw.header("Set-Cookie") != null || response.raw.priorResponse != null) hasRequestState = true
                page = response.body.orEmpty()
                if (page.isNotEmpty()) stagePages[stage] = page
                val redirects = generateSequence(response.raw.priorResponse) { it.priorResponse }
                    .filter { it.code in setOf(301, 302, 303, 307, 308) }.toList().asReversed()
                val requested = redirects.firstOrNull()?.request?.url
                val final = response.raw.request.url
                if (requests.size == 12) requests.removeAt(requests.lastIndex)
                requests.add(RepairHttpEvidence(stage, response.raw.request.method,
                    final.forEvidence(), response.code(), AiRepairPayload.excerpt(page).take(2000), response.encoding?.httpCharset,
                    response.encoding, requested?.forEvidence(), redirects.map { it.code }))
                val blocked = ChallengeSolver.isChallenge(response.raw, response.body)
                if (blocked || response.code() in 400..599) throw SourceCheckHttpException(response.code(), blocked)
                if (stage in setOf(RepairStage.search, RepairStage.explore) && source.loginCheckJs.isNullOrBlank() && response.isSuccessful() &&
                    requested != null && requested.encodedPath != "/" && final.encodedPath == "/" && final.query == null) {
                    searchLandedOnHome = true
                    throw ContentEmptyException(landingReason(stage))
                }
            }
        }
        val evidence = try {
            runEngine(user.id, SourceCheckService.TIMEOUT, ctx = context) {
                onStage(stage)
                if (input != null) {
                    val text = input.read(source)
                    recordContentSample(text, samples, diagnostics)
                    if (text.isBlank()) throw ContentEmptyException("正文为空")
                    hits["content.nonEmpty"] = 1
                    return@runEngine RepairEvidence(null, "", "", requests.toList(), hits = hits.toMap(), samples = samples.toMap(), diagnostics = diagnostics.toList())
                }
                var book = if (exploreUrl != null) {
                    val books = WebBook.exploreBookAwait(source, exploreUrl)
                    hits["explore.book"] = books.size
                    val first = books.firstOrNull()
                        ?: throw ContentEmptyException("发现分类没有结果")
                    samples["explore.first"] = mapOf(
                        "name" to sampleText(first.name),
                        "author" to sampleText(first.author),
                        "bookUrl" to sampleText(first.bookUrl, 160),
                    )
                    if (first.name.isBlank()) diagnostics += "empty_book_name"
                    if (first.bookUrl.isBlank()) diagnostics += "empty_book_url"
                    if (!exploreFullChain) {
                        return@runEngine RepairEvidence(null, "", "", requests.toList(), hits = hits.toMap(), samples = samples.toMap(), diagnostics = diagnostics.toList())
                    }
                    first.toBook()
                } else {
                    if (source.searchUrl.isNullOrBlank()) throw IllegalArgumentException("书源没有搜索地址，无法修复")
                    val explicitKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() }
                    val sourceCheckKeyword = source.ruleSearch?.checkKeyWord?.trim()?.takeIf { it.isNotEmpty() }
                    val key = explicitKeyword ?: sourceCheckKeyword ?: SourceCheckService.DEFAULT_KEYWORD
                    var books = WebBook.searchBookAwait(source, key)
                    if (books.isEmpty() && explicitKeyword == null && sourceCheckKeyword == null && key == SourceCheckService.DEFAULT_KEYWORD) {
                        // 兜底词失败（如站方触发搜索冷却或规则本身失效）时恢复首轮真实页面与请求证据，避免污染 AI 诊断页
                        val firstPage = page
                        val firstStagePage = stagePages[stage]
                        val firstReqCount = requests.size
                        val firstLanded = searchLandedOnHome
                        val fallbackBooks = runCatching { WebBook.searchBookAwait(source, SourceCheckService.FALLBACK_KEYWORD) }.getOrNull()
                        if (!fallbackBooks.isNullOrEmpty()) {
                            books = fallbackBooks
                        } else {
                            page = firstPage
                            if (firstStagePage != null) stagePages[stage] = firstStagePage else stagePages.remove(stage)
                            while (requests.size > firstReqCount) requests.removeAt(requests.lastIndex)
                            searchLandedOnHome = firstLanded
                        }
                    }
                    hits["search.book"] = books.size
                    val first = books.firstOrNull()
                        ?: throw ContentEmptyException("搜索“$key”没有结果")
                    samples["search.first"] = mapOf(
                        "name" to sampleText(first.name),
                        "author" to sampleText(first.author),
                        "bookUrl" to sampleText(first.bookUrl, 160),
                        "coverUrl" to sampleText(first.coverUrl, 160),
                    )
                    if (first.name.isBlank()) diagnostics += "empty_book_name"
                    if (first.bookUrl.isBlank()) diagnostics += "empty_book_url"
                    hits["search.name"] = if (first.name.isBlank()) 0 else 1
                    first.toBook()
                }
                stage = RepairStage.bookInfo
                onStage(stage)
                page = book.infoHtml.orEmpty()
                book = WebBook.getBookInfoAwait(source, book)
                if (page.isBlank()) page = book.infoHtml.orEmpty()
                if (page.isNotEmpty()) stagePages[RepairStage.bookInfo] = page
                hits["bookInfo.name"] = if (book.name.isBlank()) 0 else 1
                hits["bookInfo.tocUrl"] = if (book.tocUrl.isBlank()) 0 else 1
                samples["bookInfo"] = mapOf(
                    "name" to sampleText(book.name),
                    "author" to sampleText(book.author),
                    "tocUrl" to sampleText(book.tocUrl, 160),
                    "introLen" to book.intro.orEmpty().length,
                )
                stage = RepairStage.toc
                onStage(stage)
                page = book.tocHtml.orEmpty().ifBlank { if (book.tocUrl.isBlank() || book.tocUrl == book.bookUrl) book.infoHtml.orEmpty() else "" }
                if (page.isNotEmpty()) stagePages[RepairStage.toc] = page
                val chapters = WebBook.getChapterListAwait(source, book).getOrThrow()
                hits["toc.chapters"] = chapters.size
                samples["toc.first3"] = chapters.take(3).map { ch ->
                    mapOf("title" to sampleText(ch.title), "url" to sampleText(ch.url, 160), "isVolume" to ch.isVolume)
                }
                if (chapters.size == 1) diagnostics += "single_chapter_toc"
                val chapter = chapters.firstOrNull { !it.isVolume } ?: throw TocEmptyException("目录为空")
                stage = RepairStage.content
                onStage(stage)
                page = if (chapter.url == book.bookUrl) book.tocHtml.orEmpty() else ""
                if (chapter.url != book.bookUrl && book.variable.isNullOrBlank() && chapter.variable.isNullOrBlank() && !urlOptions.containsMatchIn(chapter.url)) {
                    chapterInput = ChapterInput(book.copy(), chapter.copy())
                }
                val contentText = WebBook.getContentAwait(source, book, chapter, needSave = false)
                recordContentSample(contentText, samples, diagnostics)
                if (contentText.isBlank()) throw ContentEmptyException("正文为空")
                hits["content.nonEmpty"] = 1
                RepairEvidence(null, "", "", requests.toList(), hits = hits.toMap(), samples = samples.toMap(), diagnostics = diagnostics.toList())
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            collectEncodingDiagnostics()
            RepairEvidence(stage, "校验操作超时（单源执行限时 ${SourceCheckService.TIMEOUT / 1000} 秒），请检查网站响应和代理后重试", page, requests.toList(), "timeout", hits.toMap(), samples = samples.toMap(), diagnostics = diagnostics.toList())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            collectEncodingDiagnostics()
            val type = if (searchLandedOnHome) "search-landing" else SourceCheckErrors.classify(e)
            val detail = if (searchLandedOnHome) landingReason(stage)
                else e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            RepairEvidence(stage, AiRepairPayload.redact(SourceCheckErrors.reason(type, detail)), page, requests.toList(), type, hits.toMap(), samples = samples.toMap(), diagnostics = diagnostics.toList())
        }
        return Check(evidence, chapterInput.takeUnless { hasRequestState }, stagePages.toMap())
    }

    internal fun canReuseChapter(source: BookSource): Boolean {
        val stateful = Regex("(?i)@(?:web)?js:|</?js>|^\\s*<|\\{\\{|@get:|@put:|javascript:|webview")
        if (listOf(source.jsLib, source.loginUrl, source.loginUi, source.loginCheckJs, source.ruleToc?.formatJs,
                source.ruleToc?.preUpdateJs, source.ruleContent?.webJs, source.ruleContent?.callBackJs,
                source.ruleContent?.payAction, source.ruleContent?.contentBatch, source.ruleContent?.imageDecode).any { !it.isNullOrBlank() }) return false
        val json = io.legado.app.utils.GSON.toJsonTree(source).asJsonObject
        val search = source.searchUrl.orEmpty().replace("{{key}}", "")
        return !urlOptions.containsMatchIn(search) && !stateful.containsMatchIn(search) &&
            !stateful.containsMatchIn(source.header.orEmpty()) && RepairStage.entries.all { stage ->
            json.getAsJsonObject(stage.rule)?.entrySet()?.none { (_, value) ->
                value.isJsonPrimitive && value.asJsonPrimitive.isString && stateful.containsMatchIn(value.asString)
            } != false
        }
    }

    private val urlOptions = Regex(",\\s*\\{")

    private fun landingReason(stage: RepairStage): String = if (stage == RepairStage.explore)
        "发现请求跳转到站点首页，请检查发现分类。" else "搜索请求跳转到站点首页，请检查搜索入口。"

    private fun sampleText(value: String?, max: Int = 120): String =
        AiRepairPayload.redact(value.orEmpty()).replace(Regex("\\s+"), " ").trim().take(max)

    private fun recordContentSample(text: String, samples: MutableMap<String, Any?>, diagnostics: MutableSet<String>) {
        val trimmed = text.trim()
        samples["content.length"] = trimmed.length
        samples["content.preview"] = sampleText(trimmed, 240)
        if (trimmed.contains('\uFFFD')) diagnostics += "content_mojibake"
        if (trimmed.length in 1..49) diagnostics += "short_content"
    }
}

private fun HttpUrl.forEvidence(): String = AiRepairPayload.redact(
    newBuilder().query(null).fragment(null).username("").password("").build().toString(),
)

class RepairChallengeException : Exception("网站需要验证，已停止 AI 修复，请完成验证后重试")
