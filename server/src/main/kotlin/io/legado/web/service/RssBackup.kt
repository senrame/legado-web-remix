package io.legado.web.service

import com.google.gson.JsonObject
import io.legado.app.data.entities.RssSource
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.web.auth.UserPrincipal
import io.legado.web.db.RssArticleStates
import io.legado.web.db.RssSources
import io.legado.web.db.dbQuery
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

internal class RssBackup(private val rss: RssService) {
    data class AppStar(val origin: String, val link: String, val title: String, val pubDate: String?,
        val content: String?, val image: String?, val description: String? = null)
    data class State(val sourceUrl: String, val sharedSource: Boolean, val article: RssArticle)
    data class Restore(val sources: List<Pair<RssSource, JsonObject>>, val states: List<State>, val skipped: Int)
    data class Restored(val sources: Int, val states: Int, val skipped: Int)

    suspend fun export(user: UserPrincipal): Map<String, String> = dbQuery {
        val configs = RssSources.selectAll().where { RssSources.ownerId eq user.id }
            .map { GSON.fromJson(it[RssSources.json], JsonObject::class.java) }
        val states = RssArticleStates.join(RssSources, JoinType.INNER, additionalConstraint = {
            RssArticleStates.sourceId eq RssSources.id
        }).selectAll().where {
            (RssArticleStates.userId eq user.id) and ((RssSources.ownerId eq user.id) or (RssSources.public eq true)) and
                ((RssArticleStates.read eq true) or (RssArticleStates.starred eq true))
        }.map {
            val item = GSON.fromJson(it[RssArticleStates.article], RssArticle::class.java)
            State(it[RssSources.url], it[RssSources.ownerId] != user.id,
                item.copy(read = it[RssArticleStates.read], starred = it[RssArticleStates.starred], access = null))
        }
        val stars = states.filter { it.article.starred }.mapNotNull { state ->
            val a = state.article
            a.link?.let { AppStar(state.sourceUrl, it, a.title, a.date, a.html, a.image) }
        }.distinctBy { it.origin to it.link }
        mapOf(SOURCES to GSON.toJson(configs), STARS to GSON.toJson(stars), STATES to GSON.toJson(states))
    }

    fun prepare(user: UserPrincipal, files: Map<String, String>, canAdd: Boolean, stage: (String) -> Unit): Restore {
        stage(SOURCES)
        val entries = files[SOURCES]?.let { GSON.fromJsonArray<JsonObject>(it).getOrThrow() }.orEmpty()
        val sources = rss.prepareBackupSources(user, entries, canAdd)
        stage(STATES)
        val states = files[STATES]?.let { GSON.fromJsonArray<State>(it).getOrThrow() }.orEmpty().map {
            require(it.sourceUrl.isNotBlank() && it.article.key.matches(Regex("[0-9a-f]{64}")))
            it.copy(article = sanitize(it.article))
        }
        val webStars = states.filter { it.article.starred }.map { it.sourceUrl to it.article.link }.toSet()
        stage(STARS)
        val appStars = files[STARS]?.let { GSON.fromJsonArray<AppStar>(it).getOrThrow() }.orEmpty().mapNotNull {
            require(it.origin.isNotBlank() && it.link.isNotBlank() && it.title.isNotBlank())
            if ((it.origin to it.link) in webStars) return@mapNotNull null
            val link = rssHttpUrl(it.origin, it.link) ?: return@mapNotNull null
            State(it.origin, false, sanitize(RssArticle(rssKey(link), it.title, link, it.pubDate.orEmpty(),
                it.content ?: it.description.orEmpty(), it.image, starred = true)))
        }
        return Restore(sources, states + appStars, entries.size - sources.size)
    }

    fun write(user: UserPrincipal, restore: Restore): Restored {
        restore.sources.forEach { (source, config) -> rss.writeImport(user, source, config, shared = false) }
        val rows = RssSources.selectAll().where { (RssSources.ownerId eq user.id) or (RssSources.public eq true) }
            .groupBy { it[RssSources.url] }
        var count = 0
        for (state in restore.states) {
            val candidates = rows[state.sourceUrl].orEmpty()
            val own = candidates.singleOrNull { it[RssSources.ownerId] == user.id }
            val shared = candidates.singleOrNull { it[RssSources.ownerId] != user.id && it[RssSources.public] }
            val row = (if (state.sharedSource) shared else own ?: shared) ?: continue
            val item = state.article
            RssArticleStates.upsert {
                it[userId] = user.id
                it[sourceId] = row[RssSources.id].value
                it[articleKey] = item.key
                it[read] = item.read
                it[starred] = item.starred
                it[article] = GSON.toJson(item)
            }
            count++
        }
        return Restored(restore.sources.size, count, restore.skipped)
    }

    private fun sanitize(article: RssArticle): RssArticle {
        require(article.title.isNotBlank() && article.html.length <= 1_000_000)
        val link = rssHttpUrl("", article.link)
        return article.copy(link = link, html = cleanRssHtml(article.html, link.orEmpty()),
            image = rssHttpUrl(link.orEmpty(), article.image), access = null)
    }

    companion object {
        const val SOURCES = "rssSources.json"
        const val STARS = "rssStar.json"
        const val STATES = "webRssArticleStates.json"
        val files = setOf(SOURCES, STARS, STATES)
    }
}
