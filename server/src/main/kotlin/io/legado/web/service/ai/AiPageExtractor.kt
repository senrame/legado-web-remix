package io.legado.web.service.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node

/**
 * Stage-aware HTML/JSON page extractor for AI rule creation and repair.
 * Prevents large navbars/sidebars/arrays from pushing actual book lists, chapter lists, or chapter bodies past PAGE_LIMIT.
 */
object AiPageExtractor {
    private val CREDENTIALS = Regex("(?i)(authorization|proxy-authorization|cookie|set-cookie|api[-_]?key|access[-_]?token|password|secret|loginUrl)")
    private val SENSITIVE_HIDDEN = Regex("(?i)(token|csrf|xsrf|nonce|sign|verify|captcha|secret|auth|session|key|pass|hash|ticket|uid|cookie|salt)")
    private val PAGINATION_TEXT = Regex("(?i)(下一页|下页|下一章|尾页|末页|next|older|more)")
    private val TOC_LINK_TEXT = Regex("(?i)(目录|章节|全部章节|查看目录|开始阅读|catalog|toc|chapter|chapters|list)")
    private val SEARCH_CUE = Regex("(?i)(搜索|搜书|查找|search|query)")
    private val NOISE_CONTAINERS = setOf("header", "nav", "footer")

    fun extract(
        body: String,
        stage: RepairStage,
        preserveForms: Boolean = false,
        limit: Int = AiRepairPayload.PAGE_LIMIT,
    ): String {
        val trimmed = body.trimStart()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
            return extractJson(body, stage, limit)
        }
        return extractHtml(body, stage, preserveForms, limit)
    }

    private fun extractJson(body: String, stage: RepairStage, limit: Int): String {
        val parsed = try {
            JsonParser.parseString(body)
        } catch (e: RuntimeException) {
            return AiRepairPayload.redact(body).take(limit)
        }
        val cleaned = cleanJson(parsed)
        val full = cleaned.toString()
        if (full.length <= limit) return full
        val maxStr = if (stage == RepairStage.content) 6000 else 1000
        val pruned = pruneJson(cleaned, maxArrayItems = 4, maxStringLen = maxStr, depth = 0).toString()
        if (pruned.length <= limit) return pruned
        val tighter = pruneJson(cleaned, maxArrayItems = 2, maxStringLen = if (stage == RepairStage.content) 3000 else 400, depth = 0).toString()
        return tighter.take(limit)
    }

    private fun cleanJson(node: JsonElement): JsonElement = when {
        node.isJsonObject -> JsonObject().also { out ->
            node.asJsonObject.entrySet().forEach { (key, value) ->
                if (!CREDENTIALS.containsMatchIn(key)) out.add(key, cleanJson(value))
            }
        }
        node.isJsonArray -> JsonArray().also { out ->
            node.asJsonArray.forEach { out.add(cleanJson(it)) }
        }
        node.isJsonPrimitive && node.asJsonPrimitive.isString -> JsonPrimitive(AiRepairPayload.redact(node.asString))
        else -> node
    }

    private fun pruneJson(node: JsonElement, maxArrayItems: Int, maxStringLen: Int, depth: Int): JsonElement = when {
        depth > 10 -> JsonPrimitive("[nested]")
        node.isJsonObject -> JsonObject().also { out ->
            node.asJsonObject.entrySet().forEach { (key, value) ->
                out.add(key, pruneJson(value, maxArrayItems, maxStringLen, depth + 1))
            }
        }
        node.isJsonArray -> JsonArray().also { out ->
            val arr = node.asJsonArray
            if (arr.size() <= maxArrayItems + 1) {
                arr.forEach { out.add(pruneJson(it, maxArrayItems, maxStringLen, depth + 1)) }
            } else {
                val headCount = (maxArrayItems - 1).coerceAtLeast(1)
                for (i in 0 until headCount) out.add(pruneJson(arr[i], maxArrayItems, maxStringLen, depth + 1))
                out.add(JsonObject().apply { addProperty("__omitted_items__", arr.size() - headCount - 1) })
                out.add(pruneJson(arr[arr.size() - 1], maxArrayItems, maxStringLen, depth + 1))
            }
        }
        node.isJsonPrimitive && node.asJsonPrimitive.isString -> {
            val s = node.asString
            if (s.length > maxStringLen) JsonPrimitive(s.take(maxStringLen) + "...[truncated ${s.length - maxStringLen} chars]")
            else node
        }
        else -> node
    }

    private fun extractHtml(body: String, stage: RepairStage, preserveForms: Boolean, limit: Int): String {
        val doc = Jsoup.parse(body)
        val metaHeader = buildMetaHeader(doc)
        sanitizeDom(doc, preserveForms)
        val formDiscovery = if (preserveForms) extractSearchDiscovery(doc) else ""
        val bodyHtml = doc.body().html()
        val combined = buildString {
            if (metaHeader.isNotEmpty()) append(metaHeader).append('\n')
            if (formDiscovery.isNotEmpty()) append(formDiscovery).append('\n')
            append(bodyHtml)
        }
        val redactedFull = AiRepairPayload.redact(combined)
        if (redactedFull.length <= limit) return redactedFull

        // Body exceeds PAGE_LIMIT: prioritize high-signal stage containers so real data isn't truncated by navbars/sidebars.
        val focused = StringBuilder()
        if (metaHeader.isNotEmpty()) focused.append(metaHeader).append('\n')
        if (formDiscovery.isNotEmpty()) focused.append("<!-- forms -->\n").append(formDiscovery.take(limit / 3)).append('\n')

        val stageSnippets = when (stage) {
            RepairStage.search, RepairStage.explore -> extractListStageSnippets(doc, maxContainers = 3, headItems = 4, tailItems = 1)
            RepairStage.bookInfo -> extractBookInfoSnippets(doc)
            RepairStage.toc -> extractTocSnippets(doc)
            RepairStage.content -> extractContentSnippets(doc)
        }
        if (stageSnippets.isNotEmpty()) {
            focused.append("<!-- stage-candidates -->\n")
            focused.append(stageSnippets.take((limit * 7) / 10))
            focused.append('\n')
        }
        val pagination = extractPaginationLinks(doc)
        if (pagination.isNotEmpty()) {
            focused.append("<!-- pagination -->\n").append(pagination.take(1500)).append('\n')
        }
        val remaining = limit - focused.length - 32
        if (remaining > 500) {
            focused.append("<!-- body-excerpt -->\n")
            focused.append(bodyHtml.take(remaining))
        }
        return AiRepairPayload.redact(focused.toString()).take(limit)
    }

    private fun buildMetaHeader(doc: Document): String {
        val parts = mutableListOf<String>()
        val title = doc.title().trim()
        if (title.isNotEmpty()) parts += "<title>${title.take(160)}</title>"
        doc.select("meta[charset], meta[http-equiv~=content-type]").take(2).forEach { meta ->
            val charset = meta.attr("charset").trim()
            val content = meta.attr("content").trim()
            if (charset.isNotEmpty()) parts += "<meta charset=\"$charset\">"
            else if (content.isNotEmpty()) parts += "<meta http-equiv=\"Content-Type\" content=\"${content.take(100)}\">"
        }
        return parts.joinToString("\n")
    }

    private fun sanitizeDom(doc: Document, preserveForms: Boolean) {
        doc.select(if (preserveForms) "script,style,noscript,svg,iframe,template,meta,link,input[type=password]" else "script,style,noscript,svg,iframe,template,form,input,meta,link").remove()
        if (preserveForms) {
            doc.select("input").forEach { input ->
                val type = input.attr("type").trim().lowercase()
                val name = input.attr("name").trim()
                if (type == "hidden") {
                    val value = input.attr("value")
                    if (name.isEmpty() || SENSITIVE_HIDDEN.containsMatchIn(name) || CREDENTIALS.containsMatchIn(value) || value.length > 32) {
                        input.remove()
                    }
                } else {
                    input.removeAttr("value")
                }
            }
        }
        // Strip comments and noisy/secret attributes while keeping semantic selectors & lazy-load URL attrs.
        removeComments(doc)
        doc.allElements.forEach { el ->
            el.attributes().asList().forEach { attr ->
                val keyLower = attr.key.lowercase()
                when {
                    CREDENTIALS.containsMatchIn(attr.key) || CREDENTIALS.containsMatchIn(attr.value) -> el.removeAttr(attr.key)
                    keyLower == "style" || keyLower.startsWith("on") -> el.removeAttr(attr.key)
                    attr.value.startsWith("data:", ignoreCase = true) && attr.value.length > 128 -> el.removeAttr(attr.key)
                }
            }
        }
    }

    private fun extractSearchDiscovery(doc: Document): String = doc.select("form, a[href]").filter { el ->
        el.tagName() == "form" ||
            SEARCH_CUE.containsMatchIn(el.text()) ||
            SEARCH_CUE.containsMatchIn(el.attr("aria-label")) ||
            SEARCH_CUE.containsMatchIn(el.attr("title")) ||
            SEARCH_CUE.containsMatchIn(el.attr("href"))
    }.take(20).joinToString("\n") { it.outerHtml() }

    private fun extractListStageSnippets(doc: Document, maxContainers: Int, headItems: Int, tailItems: Int): String {
        val candidates = doc.body().select("ul,ol,dl,tbody,div,section,main").mapNotNull { el ->
            if (isNoiseContainer(el)) return@mapNotNull null
            val children = el.children()
            if (children.size < 3) return@mapNotNull null
            val linkedChildren = children.count { it.selectFirst("a[href]") != null || it.tagName() == "a" && it.hasAttr("href") }
            if (linkedChildren < 3) return@mapNotNull null
            // Prefer containers whose direct children are leaf/card items rather than whole-page wrappers.
            val avgChildHtml = children.take(6).map { it.outerHtml().length }.average()
            if (avgChildHtml > 4000) return@mapNotNull null
            val hasImg = el.selectFirst("img") != null
            val textRichness = children.take(6).sumOf { it.text().trim().length.coerceAtMost(200) }
            val score = linkedChildren * 12 + textRichness / 4 + (if (hasImg) 60 else 0) - el.parents().size * 2
            el to score
        }.sortedByDescending { it.second }

        val picked = selectNonOverlapping(candidates.map { it.first }, maxContainers)
        return picked.joinToString("\n") { sampleContainer(it, headItems, tailItems) }
    }

    private fun extractBookInfoSnippets(doc: Document): String {
        val blocks = mutableListOf<Element>()
        doc.body().select("h1").firstOrNull()?.let { h1 ->
            val card = h1.parents().firstOrNull { !isNoiseContainer(it) && it.tagName() in setOf("div", "section", "article", "main") && it.outerHtml().length in 200..10000 } ?: h1.parent()
            if (card != null && card.tagName() != "body") blocks.add(card)
        }
        val tocLinks = doc.body().select("a[href]").filter { a ->
            !isNoiseContainer(a) && (TOC_LINK_TEXT.containsMatchIn(a.text()) || TOC_LINK_TEXT.containsMatchIn(a.attr("href")))
        }.take(10)
        val out = StringBuilder()
        selectNonOverlapping(blocks, 2).forEach { out.append(it.outerHtml().take(9000)).append('\n') }
        if (tocLinks.isNotEmpty()) {
            out.append("<!-- toc-links -->\n")
            tocLinks.forEach { out.append(it.outerHtml()).append('\n') }
        }
        return out.toString()
    }

    private fun extractTocSnippets(doc: Document): String {
        val candidates = doc.body().select("ul,ol,dl,div,section,tbody").mapNotNull { el ->
            if (isNoiseContainer(el)) return@mapNotNull null
            val items = el.children().filter { it.tagName() == "a" && it.hasAttr("href") || it.selectFirst("a[href]") != null }
            if (items.size < 4) return@mapNotNull null
            val avgLen = items.take(8).map { it.outerHtml().length }.average()
            if (avgLen > 1200) return@mapNotNull null
            el to (items.size * 10 - (avgLen / 40).toInt())
        }.sortedByDescending { it.second }

        val picked = selectNonOverlapping(candidates.map { it.first }, 2)
        return picked.joinToString("\n") { sampleContainer(it, headItems = 6, tailItems = 3) }
    }

    private fun extractContentSnippets(doc: Document): String {
        val candidates = doc.body().select("article,main,div,section").mapNotNull { el ->
            if (isNoiseContainer(el)) return@mapNotNull null
            if (el.tagName() == "body") return@mapNotNull null
            val text = el.text().trim()
            if (text.length < 80) return@mapNotNull null
            val linkTextLen = el.select("a").sumOf { it.text().length }
            val proseLen = (text.length - linkTextLen).coerceAtLeast(0)
            if (proseLen < 60) return@mapNotNull null
            val htmlLen = el.outerHtml().length
            if (htmlLen > 45000 && el.children().any { it.text().length > text.length * 0.75 }) return@mapNotNull null
            val pCount = el.select("p,br").size
            val score = proseLen + pCount * 40 - linkTextLen * 2 - (htmlLen / 50)
            el to score
        }.sortedByDescending { it.second }

        val best = candidates.firstOrNull()?.first ?: return ""
        val html = best.outerHtml()
        return if (html.length <= 16000) html else html.take(16000) + "\n<!-- content truncated -->"
    }

    private fun extractPaginationLinks(doc: Document): String = doc.body().select("a[href]").filter { a ->
        PAGINATION_TEXT.containsMatchIn(a.text()) ||
            a.attr("rel").equals("next", ignoreCase = true) ||
            a.className().contains("next", ignoreCase = true)
    }.distinctBy { it.attr("href") }.take(8).joinToString("\n") { it.outerHtml() }

    private fun sampleContainer(el: Element, headItems: Int, tailItems: Int): String {
        val children = el.children()
        if (children.size <= headItems + tailItems + 1 && el.outerHtml().length <= 6000) {
            return el.outerHtml()
        }
        val tag = el.tagName()
        val attrs = el.attributes().joinToString(" ") { "${it.key}=\"${it.value.replace("\"", "&quot;")}\"" }
        val open = if (attrs.isEmpty()) "<$tag>" else "<$tag $attrs>"
        val sb = StringBuilder(open).append('\n')
        children.take(headItems).forEach { sb.append(it.outerHtml().take(1200)).append('\n') }
        val omitted = children.size - headItems - tailItems
        if (omitted > 0) sb.append("<!-- ... $omitted more sibling items omitted ... -->\n")
        if (tailItems > 0 && children.size > headItems) {
            children.takeLast(tailItems.coerceAtMost(children.size - headItems)).forEach {
                sb.append(it.outerHtml().take(1200)).append('\n')
            }
        }
        sb.append("</$tag>")
        return sb.toString()
    }

    private fun isNoiseContainer(el: Element): Boolean {
        if (el.tagName() in NOISE_CONTAINERS) return true
        val role = el.attr("role").lowercase()
        if (role in setOf("navigation", "banner", "contentinfo")) return true
        return el.parents().any { it.tagName() in NOISE_CONTAINERS }
    }

    private fun selectNonOverlapping(elements: List<Element>, max: Int): List<Element> {
        val selected = mutableListOf<Element>()
        for (el in elements) {
            if (selected.size >= max) break
            val overlaps = selected.any { existing -> existing == el || existing.parents().contains(el) || el.parents().contains(existing) }
            if (!overlaps) selected.add(el)
        }
        return selected
    }

    private fun removeComments(node: Node) {
        var i = 0
        while (i < node.childNodeSize()) {
            val child = node.childNode(i)
            if (child is Comment) child.remove()
            else {
                removeComments(child)
                i++
            }
        }
    }
}
