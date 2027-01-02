package io.legado.web

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.ExploreRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.engine.Engine
import io.legado.app.utils.GSON
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.SettingService
import io.legado.web.service.SourceCheckService
import io.legado.web.service.SourceService
import io.legado.web.service.UserService
import io.legado.web.service.ai.*
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiRuleLinterAndExtractorTest {
    @Test
    fun ruleLinterCatchesCommonLegadoMistakesAndAllowsValidRules() {
        assertTrue(AiRuleLinter.checkSearchUrl("/search.php;post=k={{key}}") != null)
        assertTrue(AiRuleLinter.checkSearchUrl("""/search.php,{"method":"POST","body":"k={{key}}","charset":"gbk"}""") == null)

        val badCases = listOf(
            "name" to "@css:h3.title",
            "bookUrl" to "@css:a.link",
            "coverUrl" to "@css:img.cover",
            "content" to "@css:#chapter-body",
            "bookList" to "@css:ul.list li@text",
            "name" to "@css:div@tag.a@text",
            "name" to "@css:div:visible@text",
            "bookList" to "$[",
        )
        badCases.forEach { (field, rule) ->
            val issues = AiRuleLinter.lintRule(field, rule)
            assertTrue(issues.any { it.severity == AiRuleLinter.Severity.ERROR }, "expected lint error for $field=$rule")
        }

        val goodCases = listOf(
            "bookList" to "@css:article.card, article.row||div.item",
            "name" to "@css:h3:contains(书) a@text||a@text",
            "bookUrl" to "@css:a.link@href",
            "coverUrl" to "@css:img@data-src||img@src",
            "content" to "@css:#chapter-body@html",
            "bookList" to "class.list@tag.li",
            "bookList" to "$.data.items[*]",
            "name" to "@js:String(result).trim()",
        )
        goodCases.forEach { (field, rule) ->
            val issues = AiRuleLinter.lintRule(field, rule)
            assertTrue(issues.isEmpty(), "expected no lint error for $field=$rule, got $issues")
        }
    }

    @Test
    fun pageExtractorKeepsLateStageContainersMetaCharsetSafeHiddenInputsAndValidPrunedJson() {
        val navNoise = "<nav>" + (1..600).joinToString("") { "<a href='/nav/$it'>Nav Item $it with padding text</a>" } + "</nav>"
        val bookCards = (1..20).joinToString("") { "<li class='book-item'><a href='/book/$it'>Novel Title $it</a><span>Author $it</span></li>" }
        val bigSearchHtml = """
            <html><head><title>Novel Site</title><meta charset="gbk"></head>
            <body>$navNoise<form action="/search.php" method="post">
              <input name="searchkey" value="private-input">
              <input type="hidden" name="searchtype" value="all">
              <input type="hidden" name="csrf_token" value="secret-csrf">
            </form><ul class="real-results">$bookCards</ul><a href="/search?page=2">下一页</a></body></html>
        """.trimIndent()
        assertTrue(bigSearchHtml.length > AiRepairPayload.PAGE_LIMIT)

        val extractedSearch = AiPageExtractor.extract(bigSearchHtml, RepairStage.search, preserveForms = true)
        assertTrue(extractedSearch.length <= AiRepairPayload.PAGE_LIMIT)
        assertTrue(extractedSearch.contains("""charset="gbk""""))
        assertTrue(extractedSearch.contains("searchtype"))
        assertTrue(extractedSearch.contains("all"))
        assertFalse(extractedSearch.contains("secret-csrf"))
        assertFalse(extractedSearch.contains("private-input"))
        assertTrue(extractedSearch.contains("real-results"))
        assertTrue(extractedSearch.contains("Novel Title 1"))
        assertTrue(extractedSearch.contains("下一页"))

        val prose = (1..40).joinToString("") { "<p>Paragraph $it of the actual chapter text located far past the giant navbar.</p>" }
        val bigContentHtml = "<html><body>$navNoise<article id='real-chapter'>$prose</article></body></html>"
        val extractedContent = AiPageExtractor.extract(bigContentHtml, RepairStage.content)
        assertTrue(extractedContent.contains("real-chapter"))
        assertTrue(extractedContent.contains("Paragraph 1 of the actual chapter text"))

        val bigJson = GSON.toJson(mapOf(
            "code" to 0,
            "cookie" to "must-strip",
            "data" to mapOf(
                "items" to (1..250).map { mapOf("id" to it, "title" to "Book $it " + "x".repeat(160)) },
                "nextPage" to 2,
            ),
        ))
        assertTrue(bigJson.length > AiRepairPayload.PAGE_LIMIT)
        val extractedJson = AiPageExtractor.extract(bigJson, RepairStage.search)
        assertTrue(extractedJson.length <= AiRepairPayload.PAGE_LIMIT)
        assertFalse(extractedJson.contains("must-strip"))
        val parsed = JsonParser.parseString(extractedJson).asJsonObject
        val data = parsed.getAsJsonObject("data")
        assertEquals(2, data["nextPage"].asInt)
        assertTrue(data.getAsJsonArray("items").toString().contains("__omitted_items__"))
    }

    @Test
    fun responsesSseRepairRunsLinterPrecheckCapturesSamplesAndRepairsGbkSearchUrl() = runBlocking {
        val db = Files.createTempFile("ai-phase2-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${db.absolutePath}", "", "", 1))
        Engine.secret = "ai-phase2-test"
        val gbk = Charset.forName("GBK")
        val modelRound = AtomicInteger()
        val searchHits = AtomicInteger()
        val seenInputs = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            exchange.use { ex ->
                when (ex.requestURI.path) {
                    "/v1/responses" -> {
                        val req = JsonParser.parseString(ex.requestBody.bufferedReader().readText()).asJsonObject
                        seenInputs += req["input"].asString
                        val round = modelRound.incrementAndGet()
                        val patch = if (round == 1) {
                            // Deliberately omit @href so AiRuleLinter catches it before wasting an HTTP round.
                            """{"bookUrl":"@css:a"}"""
                        } else {
                            """{"searchUrl":"/search.php,{\"method\":\"POST\",\"body\":\"q={{key}}\",\"charset\":\"gbk\"}","bookList":"@css:.gbk-row"}"""
                        }
                        val compact = com.google.gson.Gson()
                        val sse = listOf(
                            "event: response.reasoning_summary_text.delta\ndata: " + compact.toJson(mapOf("type" to "response.reasoning_summary_text.delta", "delta" to "Detected GBK encoding")),
                            "event: response.output_text.delta\ndata: " + compact.toJson(mapOf("type" to "response.output_text.delta", "delta" to patch)),
                            "event: response.completed\ndata: " + compact.toJson(mapOf("type" to "response.completed", "response" to mapOf("status" to "completed"))),
                        ).joinToString("\n\n") + "\n\n"
                        val bytes = sse.toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/search.php" -> {
                        searchHits.incrementAndGet()
                        val rawBody = ex.requestBody.readBytes().toString(Charsets.ISO_8859_1)
                        val decoded = if (ex.requestMethod == "POST") URLDecoder.decode(rawBody.substringAfter("q=", ""), "GBK") else ""
                        val html = if (decoded == "测试") {
                            """<html><head><meta charset="gbk"></head><body><div class="gbk-row"><a href="/book/1">测试小说</a></div></body></html>"""
                        } else {
                            """<html><head><meta charset="gbk"></head><body><p>没有找到结果</p></body></html>"""
                        }
                        val bytes = html.toByteArray(gbk)
                        ex.responseHeaders.add("Content-Type", "text/html; charset=gbk")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/book/1" -> {
                        val bytes = """<html><body><h1>测试小说</h1><a class="toc" href="/toc/1">目录</a></body></html>""".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/toc/1" -> {
                        val bytes = """<html><body><ul class="chs"><li><a href="/ch/1">第一章</a></li><li><a href="/ch/2">第二章</a></li></ul></body></html>""".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    else -> {
                        val bytes = """<html><body><div class="body">这是一段足够长的正文内容用于验证样本摘要回传。</div></body></html>""".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                }
            }
        }
        server.start()
        try {
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val models = AiModelService()
            val user = UserPrincipal(1, "admin", "admin")
            val source = BookSource(
                bookSourceUrl = base,
                bookSourceName = "GbkSite",
                searchUrl = "/search.php?q={{key}}",
            ).apply {
                ruleSearch = SearchRule(bookList = "@css:.old-row", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleBookInfo = BookInfoRule(name = "@css:h1@text", tocUrl = "@css:a.toc@href")
                ruleToc = TocRule(chapterList = "@css:ul.chs li", chapterName = "@css:a@text", chapterUrl = "@css:a@href")
                ruleContent = ContentRule(content = "@css:.body@html")
            }
            val sourceId = sources.save(user, null, source, false)
            val model = models.save(user, null, AiModelInput(
                name = "RespSSE",
                baseUrl = "$base/v1",
                model = "gpt-5",
                apiKey = "resp-sse-key",
                apiFormat = AiApiFormat.RESPONSES.wire,
                stream = true,
                reasoningEffort = "low",
            ))

            val events = mutableListOf<JsonObject>()
            AiRepairService(sources, models, settings).repair(user, RepairRequest(sourceId, model.id, "测试")) {
                events += GSON.toJsonTree(it).asJsonObject
            }

            // Round 1 was caught by linter pre-check, so /search.php was only hit twice: initial check + post-round-2 recheck!
            assertEquals(2, modelRound.get())
            assertEquals(2, searchHits.get())
            assertTrue(events.any { it["type"].asString == "log" && it["message"].asString == "规则预检未通过，准备重试" })
            assertTrue(events.any { it["type"].asString == "model-progress" && it["phase"].asString == "reasoning" })
            assertTrue(events.any { it["type"].asString == "model-progress" && it["phase"].asString == "output" })

            // Verify round 1 prompt included GBK encoding hint & searchUrl allowed, and round 2 received linter feedback.
            assertTrue(seenInputs[0].contains("Encoding hint"))
            assertTrue(seenInputs[0].contains("searchUrl"))
            assertTrue(seenInputs[1].contains("@href"))

            val finalEvidence = events.last { it["type"].asString == "evidence" }.getAsJsonObject("evidence")
            assertTrue(finalEvidence["stage"] == null || finalEvidence["stage"].isJsonNull)
            val samples = finalEvidence.getAsJsonObject("samples")
            assertEquals("测试小说", samples.getAsJsonObject("search.first")["name"].asString)
            assertEquals("第一章", samples.getAsJsonArray("toc.first3")[0].asJsonObject["title"].asString)
            assertTrue(samples["content.preview"].asString.contains("正文内容"))

            val result = events.single { it["type"].asString == "result" }
            assertTrue(result["autoApplicable"].asBoolean)
            val patched = GSON.fromJson(result["source"].asString, BookSource::class.java)
            assertTrue(patched.searchUrl.orEmpty().contains("gbk"))
            assertEquals("@css:.gbk-row", patched.ruleSearch?.bookList)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun createGeneratesBookInfoBeforeTocWhenCatalogIsOnSeparatePage() = runBlocking {
        val db = Files.createTempFile("ai-create-toc-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${db.absolutePath}", "", "", 1))
        Engine.secret = "ai-create-toc-test"
        val stagesRequested = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            exchange.use { ex ->
                val body = when (ex.requestURI.path) {
                    "/v1/chat/completions" -> {
                        val messages = JsonParser.parseString(ex.requestBody.bufferedReader().readText()).asJsonObject.getAsJsonArray("messages")
                        val user = messages[messages.size() - 1].asJsonObject["content"].asString
                        val idx = user.indexOf("\n{")
                        val reply = if (idx < 0) {
                            stagesRequested += "init"
                            """{"searchUrl":"/search?q={{key}}","ruleSearch":{"bookList":"@css:.item","name":"@css:a@text","bookUrl":"@css:a@href"}}"""
                        } else {
                            val payload = JsonParser.parseString(user.substring(idx + 1)).asJsonObject
                            val stage = payload["stage"].asString
                            stagesRequested += stage
                            when (stage) {
                                "bookInfo" -> """{"name":"@css:h1@text","tocUrl":"@css:a.toc@href"}"""
                                "toc" -> """{"chapterList":"@css:ul.toc li","chapterName":"@css:a@text","chapterUrl":"@css:a@href"}"""
                                else -> """{"content":"@css:#body@html"}"""
                            }
                        }
                        GSON.toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to reply)))))
                    }
                    "/search" -> "<div class='item'><a href='/book/1'>Novel</a></div>"
                    "/book/1" -> "<h1>Novel</h1><a class='toc' href='/toc/1'>Catalog</a>"
                    "/toc/1" -> "<ul class='toc'><li><a href='/ch/1'>Ch 1</a></li><li><a href='/ch/2'>Ch 2</a></li></ul>"
                    "/ch/1" -> "<div id='body'><p>Chapter body text.</p></div>"
                    else -> "<form action='/search'><input name='q'></form>"
                }.toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
        }
        server.start()
        try {
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val models = AiModelService()
            val user = UserPrincipal(1, "admin", "admin")
            val model = models.save(user, null, AiModelInput("mock", "$base/v1", "mock", "secret", stream = false))
            val events = mutableListOf<JsonObject>()
            AiRepairService(sources, models, settings).create(user, CreateSourceRequest(base, "Novel", model.id)) {
                events += GSON.toJsonTree(it).asJsonObject
            }
            assertEquals(listOf("init", "bookInfo", "toc", "content"), stagesRequested.toList())
            val result = events.single { it["type"].asString == "result" }
            val created = GSON.fromJson(result["source"].asString, BookSource::class.java)
            assertEquals("@css:a.toc@href", created.ruleBookInfo?.tocUrl)
            assertEquals("@css:ul.toc li", created.ruleToc?.chapterList)
            assertEquals("@css:#body@html", created.ruleContent?.content)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun largeTocRuleAndDenseHtmlPageStayWithinPromptLimitViaDynamicBudgeting() {
        val hugeJsRule = "@js:\n" + (1..600).joinToString("\n") { "var line$it = \"helper_value_$it\";" }
        assertTrue(hugeJsRule.length > 20_000)
        val denseTocHtml = "<html><body><ul class=\"chapters\">" +
            (1..1500).joinToString("\n") { "<li class=\"row\"><a href=\"/book/100/ch-$it.html\" title=\"Chapter $it\">第${it}章 标题内容</a></li>" } +
            "</ul></body></html>"
        assertTrue(denseTocHtml.length > 100_000)
        val source = BookSource(bookSourceUrl = "https://novel.example", bookSourceName = "BigToc").apply {
            ruleToc = TocRule(chapterList = hugeJsRule, chapterName = "@css:a@text", chapterUrl = "@css:a@href")
        }
        val pair = AiRepairPayload.promptPair(
            RepairStage.toc,
            source,
            RepairEvidence(RepairStage.toc, "Parameter must not be empty (<script>#1) " + "x".repeat(4000), denseTocHtml),
        )
        assertTrue((pair.system?.length ?: 0) + pair.user.length + 1 <= AiRepairPayload.PROMPT_LIMIT)
        val payload = JsonParser.parseString(pair.user.substring(pair.user.indexOf("\n{") + 1)).asJsonObject
        val extractedPage = payload["page"].asString
        assertTrue(extractedPage.contains("/book/100/ch-1.html"))
        assertTrue(payload["error"].asString.length <= 2000)
    }

    @Test
    fun searchLandingWithHomepageFormAllowsFixingSearchUrlAndRejectsRecommendationCheating() = runBlocking {
        val db = Files.createTempFile("ai-search-landing-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${db.absolutePath}", "", "", 1))
        Engine.secret = "ai-search-landing-test"
        val rounds = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            exchange.use { ex ->
                when (ex.requestURI.path) {
                    "/old-search" -> {
                        ex.responseHeaders.add("Location", "/")
                        ex.sendResponseHeaders(302, -1)
                    }
                    "/v1/chat/completions" -> {
                        val r = rounds.incrementAndGet()
                        val patch = if (r == 1) {
                            // Attempt to cheat by matching homepage recommendations without fixing searchUrl.
                            """{"bookList":"@css:aside.recs a"}"""
                        } else {
                            """{"searchUrl":"/find.php?kw={{key}}","bookList":"@css:.hit"}"""
                        }
                        val bytes = GSON.toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to patch))))).toByteArray()
                        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/find.php" -> {
                        val bytes = "<div class='hit'><a href='/book/9'>Found Book</a></div>".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/book/9" -> {
                        val bytes = "<h1>Found Book</h1><a class='toc' href='/toc/9'>TOC</a>".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/toc/9" -> {
                        val bytes = "<ul class='toc'><li><a href='/ch/9'>Chapter 1</a></li></ul>".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    "/ch/9" -> {
                        val bytes = "<div id='c'>Real chapter body content for landing recovery test.</div>".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                    else -> {
                        val bytes = """<html><body><form action="/find.php" method="get"><input type="text" name="kw"><button>搜索</button></form><aside class="recs"><a href="/book/9">Rec</a></aside></body></html>""".toByteArray()
                        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                }
            }
        }
        server.start()
        try {
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val models = AiModelService()
            val user = UserPrincipal(1, "admin", "admin")
            val source = BookSource(bookSourceUrl = base, bookSourceName = "LandingSite", searchUrl = "/old-search?q={{key}}").apply {
                ruleSearch = SearchRule(bookList = "@css:.old", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleBookInfo = BookInfoRule(name = "@css:h1@text", tocUrl = "@css:a.toc@href")
                ruleToc = TocRule(chapterList = "@css:ul.toc li", chapterName = "@css:a@text", chapterUrl = "@css:a@href")
                ruleContent = ContentRule(content = "@css:#c@html")
            }
            val id = sources.save(user, null, source, false)
            val model = models.save(user, null, AiModelInput("mock", "$base/v1", "mock", "secret", stream = false))
            val events = mutableListOf<JsonObject>()
            AiRepairService(sources, models, settings).repair(user, RepairRequest(id, model.id, "Found")) {
                events += GSON.toJsonTree(it).asJsonObject
            }
            assertEquals(2, rounds.get())
            assertTrue(events.any { it["type"].asString == "log" && it["message"].asString == "未修正搜索入口，准备重试" })
            val result = events.single { it["type"].asString == "result" }
            val patched = GSON.fromJson(result["source"].asString, BookSource::class.java)
            assertEquals("/find.php?kw={{key}}", patched.searchUrl)
            assertEquals("@css:.hit", patched.ruleSearch?.bookList)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun exploreOnlySourceChecksAndRepairsFullChainAndDefaultKeywordFallsBack() = runBlocking {
        val db = Files.createTempFile("ai-explore-full-", ".db").toFile().apply { deleteOnExit() }
        DatabaseFactory.init(DbSettings("sqlite", "jdbc:sqlite:${db.absolutePath}", "", "", 1))
        Engine.secret = "ai-explore-full-test"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            exchange.use { ex ->
                val path = ex.requestURI.path
                val query = ex.requestURI.rawQuery.orEmpty()
                val body = when (path) {
                    "/v1/chat/completions" -> {
                        val req = JsonParser.parseString(ex.requestBody.bufferedReader().readText()).asJsonObject
                        val user = req.getAsJsonArray("messages").last().asJsonObject["content"].asString
                        val payload = JsonParser.parseString(user.substring(user.indexOf("\n{") + 1)).asJsonObject
                        val patch = when (payload["stage"].asString) {
                            "toc" -> """{"chapterList":"@css:ul.real-toc li"}"""
                            else -> """{"content":"@css:.real-body@html"}"""
                        }
                        GSON.toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to patch)))))
                    }
                    "/explore/hot" -> "<div class='card'><a href='/book/1'>Explore Book</a></div>"
                    "/search-fallback" -> {
                        val decoded = URLDecoder.decode(query.substringAfter("q=", ""), "UTF-8")
                        if (decoded == SourceCheckService.FALLBACK_KEYWORD) "<div class='card'><a href='/book/1'>Fallback Book</a></div>"
                        else "<div class='empty'>No result</div>"
                    }
                    "/search-cooldown" -> {
                        val decoded = URLDecoder.decode(query.substringAfter("q=", ""), "UTF-8")
                        if (decoded == SourceCheckService.FALLBACK_KEYWORD) "<div class='cooldown'>请30秒后再试</div>"
                        else "<div class='real-results'><a href='/book/1'>牧神记</a></div>"
                    }
                    "/search-dead" -> "<div class='empty'>Search disabled</div>"
                    "/book/1" -> "<h1>Explore Book</h1><a class='toc' href='/toc/1'>Catalog</a>"
                    "/toc/1" -> "<ul class='real-toc'><li><a href='/ch/1'>Ch 1</a></li><li><a href='/ch/2'>Ch 2</a></li></ul>"
                    else -> "<div class='real-body'><p>Full chain explore chapter content.</p></div>"
                }.toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
        }
        server.start()
        try {
            val settings = SettingService()
            val sources = SourceService(settings, UserService(settings))
            val models = AiModelService()
            val user = UserPrincipal(1, "admin", "admin")
            val checker = SourceCheckService(sources, settings)

            // 1. Explore-only source with broken ruleToc: check detects 目录失效 instead of skipping; AI repairs full chain!
            val exploreOnlyBroken = BookSource(
                bookSourceUrl = "$base/only",
                bookSourceName = "ExploreOnly",
                searchUrl = null,
                exploreUrl = "热门::$base/explore/hot",
            ).apply {
                ruleExplore = ExploreRule(bookList = "@css:.card", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleBookInfo = BookInfoRule(name = "@css:h1@text", tocUrl = "@css:a.toc@href")
                ruleToc = TocRule(chapterList = "@css:.broken-toc", chapterName = "@css:a@text", chapterUrl = "@css:a@href")
                ruleContent = ContentRule(content = "@css:.real-body@html")
            }
            val onlyId = sources.save(user, null, exploreOnlyBroken, false)
            val checkResults = mutableListOf<SourceCheckService.CheckResult>()
            checker.check(user, listOf(onlyId), null) { _, _, r -> checkResults += r }
            assertEquals(1, checkResults.size)
            assertFalse(checkResults[0].ok)
            assertTrue(checkResults[0].exploreOnly)
            assertEquals("目录失效", checkResults[0].stage)

            val model = models.save(user, null, AiModelInput("mock", "$base/v1", "mock", "secret", stream = false))
            val events = mutableListOf<JsonObject>()
            AiRepairService(sources, models, settings).repair(user, RepairRequest(onlyId, model.id)) {
                events += GSON.toJsonTree(it).asJsonObject
            }
            val repaired = GSON.fromJson(events.single { it["type"].asString == "result" }["source"].asString, BookSource::class.java)
            assertEquals("@css:ul.real-toc li", repaired.ruleToc?.chapterList)

            // 2. Source whose search fails but explore works: check reports exploreAvailable=true; exploreFullChain repairs content!
            val searchDeadExploreOk = BookSource(
                bookSourceUrl = "$base/dead-search",
                bookSourceName = "SearchDeadExploreOk",
                searchUrl = "$base/search-dead?q={{key}}",
                exploreUrl = "热门::$base/explore/hot",
            ).apply {
                ruleSearch = SearchRule(bookList = "@css:.card", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleExplore = ExploreRule(bookList = "@css:.card", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleBookInfo = BookInfoRule(name = "@css:h1@text", tocUrl = "@css:a.toc@href")
                ruleToc = TocRule(chapterList = "@css:ul.real-toc li", chapterName = "@css:a@text", chapterUrl = "@css:a@href")
                ruleContent = ContentRule(content = "@css:.broken-body@html")
            }
            val deadId = sources.save(user, null, searchDeadExploreOk, false)
            checkResults.clear()
            checker.check(user, listOf(deadId), null) { _, _, r -> checkResults += r }
            assertFalse(checkResults[0].ok)
            assertTrue(checkResults[0].exploreAvailable)

            events.clear()
            AiRepairService(sources, models, settings).repair(
                user,
                RepairRequest(deadId, model.id, exploreUrl = "$base/explore/hot", exploreFullChain = true),
            ) { events += GSON.toJsonTree(it).asJsonObject }
            val repairedContent = GSON.fromJson(events.single { it["type"].asString == "result" }["source"].asString, BookSource::class.java)
            assertEquals("@css:.real-body@html", repairedContent.ruleContent?.content)

            // 3. Default keyword "牧神记" returns 0 results, fallback keyword "我" succeeds automatically!
            val fallbackSource = BookSource(
                bookSourceUrl = "$base/fallback",
                bookSourceName = "FallbackKeyword",
                searchUrl = "$base/search-fallback?q={{key}}",
            ).apply {
                ruleSearch = SearchRule(bookList = "@css:.card", name = "@css:a@text", bookUrl = "@css:a@href")
                ruleBookInfo = BookInfoRule(name = "@css:h1@text", tocUrl = "@css:a.toc@href")
                ruleToc = TocRule(chapterList = "@css:ul.real-toc li", chapterName = "@css:a@text", chapterUrl = "@css:a@href")
                ruleContent = ContentRule(content = "@css:.real-body@html")
            }
            val fbId = sources.save(user, null, fallbackSource, false)
            checkResults.clear()
            checker.check(user, listOf(fbId), null) { _, _, r -> checkResults += r }
            assertTrue(checkResults[0].ok, "Default keyword fallback should pass check: ${checkResults[0]}")

            // 4. When default keyword hits a real page (broken selector) and fallback hits search cooldown,
            //    SourceStepTester must restore the original search HTML so AI never sees the cooldown page!
            val cooldownSource = BookSource(
                bookSourceUrl = "$base/cooldown",
                bookSourceName = "CooldownSearch",
                searchUrl = "$base/search-cooldown?q={{key}}",
            ).apply {
                ruleSearch = SearchRule(bookList = "@css:.broken-selector", name = "@css:a@text", bookUrl = "@css:a@href")
            }
            val cooldownEvidence = SourceStepTester().check(user, cooldownSource, null)
            assertEquals(RepairStage.search, cooldownEvidence.stage)
            assertTrue(cooldownEvidence.page.contains("real-results"), "Original search HTML must be preserved when fallback fails")
            assertFalse(cooldownEvidence.page.contains("请30秒后再试"), "Cooldown fallback page must not overwrite evidence.page")
        } finally {
            server.stop(0)
        }
    }
}
