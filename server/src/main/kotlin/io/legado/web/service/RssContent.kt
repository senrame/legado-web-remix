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

private val rssPlayerGroupLabel = Regex(
    "^(?:线路(?:[（(]点一条切换[）)])?|倍速|播放速度|选集|剧集|episodes?|playback speed|speed|streams?)\\s*[:：]?$",
    RegexOption.IGNORE_CASE,
)

internal fun cleanRssArticleHtml(raw: String, base: String, scriptPlayer: Boolean): String? {
    if (!scriptPlayer) return cleanRssHtml(raw, base)

    val body = Jsoup.parse(raw, base).body()
    body.select("video, button, select, [role=button], [data-episode], [data-ep], a[onclick]:not([href])").remove()
    for (group in body.select("div, section")) {
        val children = group.children()
        if (children.size == 2 && group.ownText().isBlank() && children[1].id().isNotEmpty() &&
            children[1].childNodeSize() == 0 && rssPlayerGroupLabel.matches(children[0].text())) {
            group.remove()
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
        val date = entry.field("pubdate", "published", "updated", "dc:date")?.text().orEmpty()
        val identity = entry.field("guid", "id")?.text()?.takeIf(String::isNotBlank) ?: link ?: "$title|$date"
        RssArticle(rssKey(identity), title, link, date, cleanRssHtml(content, base), rssHttpUrl(base, image))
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
