package io.legado.web.service

import io.legado.app.data.entities.RssSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.web.auth.BadRequestException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import org.jsoup.safety.Safelist
import kotlin.coroutines.coroutineContext

data class RssArticle(
    val key: String,
    val title: String,
    val link: String?,
    val date: String,
    val html: String,
    val image: String?,
    val read: Boolean = false,
    val starred: Boolean = false,
    val access: String? = null,
    val audio: String? = null,
    val audioAccess: String? = null,
)

private val rssArticleKey = Regex("[0-9a-f]{64}")
internal const val MAX_RSS_ARTICLE_HTML = 1_000_000

internal fun RssArticle?.isValidSnapshot(): Boolean = this != null &&
    isValidRssSnapshot(key, title, html)

private fun isValidRssSnapshot(key: String?, title: String?, html: String?): Boolean =
    key != null && rssArticleKey.matches(key) && !title.isNullOrBlank() && html != null && html.length <= MAX_RSS_ARTICLE_HTML

internal val rssHtmlSafelist: Safelist = Safelist.relaxed()
    .addProtocols("a", "href", "legado")
    .addTags("details", "summary")

internal fun cleanRssHtml(html: String, base: String): String = Jsoup.clean(html, base, rssHtmlSafelist)

private val rssAudioExt = Regex("\\.(?:mp3|m4a|aac|ogg|opus|wav|flac|weba)(?:[?#]|$)", RegexOption.IGNORE_CASE)

internal fun extractRssAudios(raw: String, base: String): List<Pair<String, String>> {
    if (raw.isBlank()) return emptyList()
    val doc = Jsoup.parseBodyFragment(raw, base)
    val seen = LinkedHashSet<String>()
    val result = ArrayList<Pair<String, String>>()
    fun addCandidate(rawUrl: String?, label: String?) {
        if (result.size >= 50) return
        val resolved = rssHttpUrl(base, rawUrl) ?: return
        val http = resolved.toHttpUrlOrNull() ?: return
        if (!RssVideo.validTarget(http)) return
        val normalized = http.toString()
        if (!seen.add(normalized)) return
        val fallback = http.pathSegments.lastOrNull { it.isNotBlank() }?.substringBeforeLast('.') ?: ""
        result.add((label?.trim()?.takeIf(String::isNotEmpty) ?: fallback) to normalized)
    }
    for (audio in doc.select("audio")) {
        val label = audio.attr("title").ifBlank { audio.attr("data-title") }
        addCandidate(audio.attr("src"), label)
        for (src in audio.select("source[src]")) {
            addCandidate(src.attr("src"), src.attr("title").ifBlank { label })
        }
    }
    for (link in doc.select("a[href]")) {
        val href = link.attr("href")
        if (rssAudioExt.containsMatchIn(href)) {
            addCandidate(href, link.text())
        }
    }
    return result
}

private val rssPlayerGroupLabel = Regex(
    "^(?:(?:播放)?(?:线路|路线)(?:\\s*[（(][^）)]{0,24}[）)])?|倍速|播放速度(?:\\s*[（(][^）)]{0,24}[）)])?|季数切换|季\\s*/\\s*系列|选集(?:播放)?|剧集(?:列表)?(?:\\s*[（(][^）)]{0,24}[）)])?|episodes?|playback speed|speed|streams?)\\s*[:：]?$",
    RegexOption.IGNORE_CASE,
)

private val rssPlayerChromeText = Regex(
    "^(?:连续播放|自动连播|退出横屏|横屏|全屏|弹幕设置|点击播放|选择播放线路|换线路会用该线路.*|播放凭证由页面自动向站点申请.*|正在加载选集[….]*|正在解析播放地址[….]*|请选择线路与选集|加载中[….]*|Loading[….]*|\\d{1,2}:\\d{2}\\s*/\\s*\\d{1,2}:\\d{2}|第\\s*\\d+\\s*集|倍速|选集|剧集|线路|路线|季数切换|取消|关闭|✕|×|—)$",
    RegexOption.IGNORE_CASE,
)

private val rssPlayerChromeSelector = listOf(
    "video", "button", "select", "input", "label:has(input)",
    "[role=button]", "[data-episode]", "[data-ep]", "[data-ep-id]", "a[onclick]:not([href])",
    "#lines", "#routes", "#ts", "#es", "#eps", "#episodes", "#epGrid", "#epbar", "#speeds", "#seasons",
    "#secRoute", "#secSeason", "#lineRow", "#routeRow", "#speedRow", "#lineList",
    "#mask", "#overlay", "#msg", "#st", "#status", "#tip", "#log", "#toast", "#spin", "#ov", "#ctrl", "#sheet",
    "#ex", "#ds", "#dpg", "#badge", "#foot", "#now", "#top", "#playbtn", "#tap",
    "#k8-lines", "#k8-act", "#k8-tip", "#k8-eps", "#k8-lab", "#k8-ph",
    "#mv-route-row", "#mv-speed-row", "#mv-quality-row", "#mv-eps-grid", "#mv-eps-title", "#mv-mask", "#mv-status",
    ".ctl", ".epbar", ".mv-tip",
).joinToString(", ")

internal fun cleanRssArticleHtml(raw: String, base: String, scriptPlayer: Boolean): String? {
    if (!scriptPlayer) return cleanRssHtml(raw, base)

    val body = Jsoup.parse(raw, base).body()
    body.select(rssPlayerChromeSelector).remove()
    for (group in body.select("div, section")) {
        val children = group.children()
        if (children.size == 2 && group.ownText().isBlank() && children[1].id().isNotEmpty() &&
            children[1].childNodeSize() == 0 && rssPlayerGroupLabel.matches(children[0].text().trim())) {
            group.remove()
        }
    }
    // 清理脚本播放器遗留的纯控制标签、空进度条和占位提示，保留真正的剧情简介、图片和链接。
    for (el in body.select("div, section, p, span, h3, h4").reversed()) {
        if (el.selectFirst("img, a[href], article") != null) continue
        val text = el.text().trim()
        if (text.isEmpty() || rssPlayerGroupLabel.matches(text) || rssPlayerChromeText.matches(text)) {
            el.remove()
        }
    }
    val cleaned = cleanRssHtml(body.html(), base)
    val content = Jsoup.parseBodyFragment(cleaned).body()
    return cleaned.takeIf { content.hasText() || content.selectFirst("img") != null }
}

private fun Element.field(vararg names: String): Element? = children().firstOrNull { it.normalName() in names }

internal fun parseStandardRss(body: String, base: String): List<RssArticle> {
    val root = Jsoup.parse(body, base, Parser.xmlParser()).children().firstOrNull()
        ?: throw BadRequestException("订阅内容不是 RSS 或 Atom")
    val entries = when (root.normalName()) {
        "rss" -> root.field("channel")?.children().orEmpty().filter { it.normalName() == "item" }
        "rdf:rdf" -> root.children().filter { it.normalName() == "item" }
        "feed" -> root.children().filter { it.normalName() == "entry" }
        else -> throw BadRequestException("订阅内容不是 RSS 或 Atom")
    }
    return entries.asSequence().take(200).mapNotNull { entry ->
        val title = entry.field("title")?.text().orEmpty().ifBlank { return@mapNotNull null }
        val link = entry.children().firstOrNull {
            it.normalName() == "link" && it.attr("rel") in setOf("", "alternate")
        }?.let { rssHttpUrl(base, it.attr("href").ifBlank { it.text() }) }
        val html = entry.field("content:encoded", "content") ?: entry.field("description", "summary")
        val content = html?.let { if (it.children().isEmpty()) it.wholeText() else it.html() }.orEmpty()
        val image = entry.field("media:thumbnail", "media:content")?.attr("url")
        val audio = entry.children().firstOrNull { el ->
            (el.normalName() == "enclosure" || el.normalName() == "media:content") &&
                (el.attr("type").startsWith("audio/", ignoreCase = true) || rssAudioExt.containsMatchIn(el.attr("url")))
        }?.attr("url")?.let { rssHttpUrl(base, it) }
            ?: extractRssAudios(content, base).firstOrNull()?.second
        val date = entry.field("pubdate", "published", "updated", "dc:date")?.text().orEmpty()
        val identity = entry.field("guid", "id")?.text()?.takeIf(String::isNotBlank) ?: link ?: "$title|$date"
        RssArticle(rssKey(identity), title, link, date, cleanRssHtml(content, base), rssHttpUrl(base, image), audio = audio)
    }.distinctBy { it.key }.toList()
}

internal fun rssHttpUrl(base: String, target: String?): String? {
    val value = target?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return (value.toHttpUrlOrNull() ?: base.toHttpUrlOrNull()?.resolve(value))?.toString()
        ?.takeUnless(io.legado.web.security.ScriptUrls::hasScript)
}

internal suspend fun parseRuleRss(source: RssSource, body: String, base: String): Pair<List<RssArticle>, String?> {
    val rule = AnalyzeRule(source = source).setCoroutineContext(coroutineContext).setContent(body, base)
    rule.setRedirectUrl(base)
    val listRule = source.ruleArticles.orEmpty()
    val next = source.ruleNextPage?.takeIf { it.isNotBlank() && !it.equals("PAGE", true) }
        ?.let { rssHttpUrl(base, rule.getString(it)) }
    val elements = rule.getElements(listRule.removePrefix("-")).let { if (listRule.startsWith('-')) it.asReversed() else it }
    val articles = elements.asSequence().take(200).mapNotNull { item ->
        rule.setContent(item, base)
        val title = rule.getString(source.ruleTitle).ifBlank { return@mapNotNull null }
        val link = rssHttpUrl(base, rule.getString(source.ruleLink))
        val date = rule.getString(source.rulePubDate)
        RssArticle(rssKey(link ?: "$title|$date"), title, link, date,
            cleanRssHtml(rule.getString(source.ruleDescription), base), rssHttpUrl(base, rule.getString(source.ruleImage)))
    }.distinctBy { it.key }.toList()
    return articles to next
}
