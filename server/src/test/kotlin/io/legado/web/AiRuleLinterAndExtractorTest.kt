package io.legado.web

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.engine.Engine
import io.legado.app.utils.GSON
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.DbSettings
import io.legado.web.db.DatabaseFactory
import io.legado.web.service.SettingService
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
}
