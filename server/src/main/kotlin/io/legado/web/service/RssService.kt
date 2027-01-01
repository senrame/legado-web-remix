package io.legado.web.service

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.entities.RssSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.GSON
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.db.RssArticleStates
import io.legado.web.db.RssSources
import io.legado.web.db.dbQuery
import io.legado.web.engine.runEngine
import io.legado.web.webview.RssPlayerBrowser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

internal fun rssKey(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

data class RssSummary(val id: Long, val name: String, val group: String?, val enabled: Boolean,
    val single: Boolean, val shared: Boolean, val editable: Boolean, val hasLogin: Boolean, val video: RssVideoHint? = null)
data class RssCategory(val name: String, val url: String)
data class RssPage(val articles: List<RssArticle>, val next: String?, val nextAccess: String?, val nextPage: Int?)
data class RssImportLink(val label: String, val url: String)
data class RssAudioTrack(val title: String, val src: String, val directUrl: String)
data class RssDocument(
    val html: String?,
    val url: String?,
    val imports: List<RssImportLink> = emptyList(),
    val video: RssVideoHint? = null,
    val poster: String? = null,
    val audios: List<RssAudioTrack> = emptyList(),
)
data class RssEdit(val config: JsonObject? = null, val shared: Boolean = false)
data class RssUpdate(val article: RssArticle, val read: Boolean, val starred: Boolean)
data class RssSavedArticle(val sourceId: Long, val article: RssArticle)

class RssService(private val sources: SourceService, secret: String) {
    internal val importQueue = ImportQueue()
    internal var legacyPlayer: RssPlayerBrowser? = null
    private val signingKey = SecretKeySpec(secret.toByteArray(), "HmacSHA256")
    private val dataHtml = Regex("^data:(?:text/html(?:;charset=utf-8)?|/[^;,]*\\.html\\??)(;base64)?,", RegexOption.IGNORE_CASE)
    private val random = SecureRandom()
    private val ephemeralMediaCookies = ConcurrentHashMap<String, EphemeralMediaCookies>()

    private fun storeEphemeralCookies(userId: Long, sourceId: Long, entry: EphemeralMediaCookies): String {
        val now = Instant.now().epochSecond
        ephemeralMediaCookies.entries.removeIf { it.value.expiresAt <= now }
        if (ephemeralMediaCookies.size >= 256) {
            ephemeralMediaCookies.entries.sortedBy { it.value.expiresAt }.take(64).forEach { ephemeralMediaCookies.remove(it.key) }
        }
        val bytes = ByteArray(16).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        ephemeralMediaCookies["$userId:$sourceId:$token"] = entry
        return token
    }

    private fun lookupEphemeralCookies(userId: Long, sourceId: Long, token: String?): EphemeralMediaCookies? {
        if (token.isNullOrBlank()) return null
        val key = "$userId:$sourceId:$token"
        val entry = ephemeralMediaCookies[key] ?: return null
        if (entry.expiresAt <= Instant.now().epochSecond) {
            ephemeralMediaCookies.remove(key)
            return null
        }
        return entry
    }

    private fun ResultRow.config() = JsonParser.parseString(this[RssSources.json]).asJsonObject
    private fun JsonObject.source(): RssSource = GSON.fromJson(this, RssSource::class.java)
    private fun visible(user: UserPrincipal) = (RssSources.ownerId eq user.id) or (RssSources.public eq true)
    private fun find(user: UserPrincipal, id: Long, own: Boolean = false): ResultRow =
        RssSources.selectAll().where {
            (RssSources.id eq id) and (if (own) RssSources.ownerId eq user.id else visible(user))
        }.firstOrNull() ?: throw NotFoundException("订阅源不存在")

    private suspend fun active(user: UserPrincipal, id: Long): RssSource = dbQuery {
        find(user, id).config().source().takeIf { it.enabled }?.also { it.runtimeId = id }
            ?: throw NotFoundException("订阅源不存在")
    }

    internal suspend fun loginSource(user: UserPrincipal, id: Long): RssSource = active(user, id).also {
        if (!it.hasLogin()) throw NotFoundException("订阅源没有设置登录界面")
    }

    internal suspend fun sourceForProxy(user: UserPrincipal, id: Long): RssSource? =
        runCatching { active(user, id) }.getOrNull()

    suspend fun list(user: UserPrincipal): List<RssSummary> = dbQuery {
        RssSources.selectAll().where { visible(user) }.map { row ->
            val source = row.config().source()
            source.customOrder to RssSummary(row[RssSources.id].value, source.sourceName, source.sourceGroup,
                source.enabled, source.singleUrl, row[RssSources.public], row[RssSources.ownerId] == user.id, source.hasLogin(),
                if (source.singleUrl) null else RssVideo.hint(source.ruleVideo, source.ruleContent, source.jsLib))
        }.sortedWith(compareBy({ it.first }, { it.second.id })).map { it.second }
    }

    suspend fun edit(user: UserPrincipal, id: Long): RssEdit = dbQuery {
        find(user, id, own = true).let { RssEdit(it.config(), it[RssSources.public]) }
    }

    suspend fun export(user: UserPrincipal): List<JsonObject> = dbQuery {
        RssSources.selectAll().where { RssSources.ownerId eq user.id }.map { it.config() }
    }

    private fun validate(user: UserPrincipal, config: JsonObject, shared: Boolean, canAdd: () -> Boolean): RssSource {
        val source = try {
            config.source()
        } catch (_: com.google.gson.JsonParseException) {
            throw BadRequestException("订阅源 JSON 格式错误")
        }
        val url = config.get("sourceUrl")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim().orEmpty()
        val name = config.get("sourceName")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim().orEmpty()
        if (config.toString().length > 1_000_000 || url.isBlank() || name.isBlank()) {
            throw BadRequestException("订阅源需要名称和地址")
        }
        if (shared && !user.isAdmin) throw ForbiddenException()
        val video = config["ruleVideo"]
        if (video != null && !video.isJsonNull && !(video.isJsonPrimitive && video.asJsonPrimitive.isString)) {
            throw BadRequestException("订阅视频规则必须是文本")
        }
        // 受限用户可以添加纯 HTTP RSS，但不能借订阅源执行书源引擎脚本。
        val plain = config.entrySet().all { (key, value) ->
            key in plainFields || value.isJsonNull || value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isBlank()
        } && runCatching { plainUrl(url) }.isSuccess
        if (!plain && !canAdd()) throw ForbiddenException("管理员未开放用户添加规则型订阅源")
        val normalized = source.copy(sourceUrl = url, sourceName = name)
        config.addProperty("sourceUrl", normalized.sourceUrl)
        config.addProperty("sourceName", normalized.sourceName)
        return normalized
    }

    suspend fun save(user: UserPrincipal, id: Long?, config: JsonObject, shared: Boolean) {
        val source = validate(user, config, shared) { sources.canAddSource(user) }
        val key = rssKey(source.sourceUrl)
        dbQuery {
            if (id == null) {
                writeImport(user, source, config, shared)
            } else {
                val previous = find(user, id, own = true).config().source()
                if (RssSources.selectAll().where { (RssSources.ownerId eq user.id) and (RssSources.key eq key) }
                        .any { it[RssSources.id].value != id }) throw BadRequestException("订阅源地址已存在")
                RssSources.update({ (RssSources.id eq id) and (RssSources.ownerId eq user.id) }) {
                    it[this.key] = key
                    it[url] = source.sourceUrl
                    it[public] = shared
                    it[json] = config.toString()
                }
                if (previous.jsLib != source.jsLib || previous.sourceUrl != source.sourceUrl) {
                    clearJsLibAfterCommit(RssSource::class.java, id)
                }
            }
        }
    }

    internal fun writeImport(user: UserPrincipal, source: RssSource, config: JsonObject, shared: Boolean) {
        val sourceKey = rssKey(source.sourceUrl)
        val previous = RssSources.selectAll().where { (RssSources.ownerId eq user.id) and (RssSources.key eq sourceKey) }.firstOrNull()
        RssSources.upsert(RssSources.ownerId, RssSources.key, onUpdateExclude = listOf(RssSources.public)) {
            it[ownerId] = user.id
            it[key] = sourceKey
            it[url] = source.sourceUrl
            it[public] = shared
            it[json] = config.toString()
        }
        if (previous != null) {
            val saved = previous.config().source()
            if (saved.jsLib != source.jsLib || saved.sourceUrl != source.sourceUrl) {
                org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager.current()
                    .clearJsLibAfterCommit(RssSource::class.java, previous[RssSources.id].value)
            }
        }
    }

    suspend fun remove(user: UserPrincipal, id: Long) = dbQuery {
        find(user, id, own = true)
        RssArticleStates.deleteWhere { sourceId eq id }
        RssSources.deleteWhere { (RssSources.id eq id) and (ownerId eq user.id) }
        clearJsLibAfterCommit(RssSource::class.java, id)
        Unit
    }

    suspend fun import(user: UserPrincipal, text: String): Int = importQueue.run(user.id) {
        importEntries(user, text, scheduled = false).let { it.added + it.updated }
    }

    internal suspend fun refreshSubscription(user: UserPrincipal, load: suspend () -> String): ImportResult = importQueue.run(user.id) {
        importEntries(user, load(), scheduled = true)
    }

    private suspend fun importEntries(user: UserPrincipal, text: String, scheduled: Boolean): ImportResult {
        if (text.length > 4_194_304) throw BadRequestException("订阅源文件过大")
        val root = try {
            JsonParser.parseString(text.removePrefix("\uFEFF"))
        } catch (_: com.google.gson.JsonParseException) {
            throw BadRequestException("订阅源 JSON 格式错误")
        }
        val entries = when {
            root.isJsonObject -> listOf(root.asJsonObject)
            root.isJsonArray && root.asJsonArray.all { it.isJsonObject } -> root.asJsonArray.map { it.asJsonObject }
            else -> throw BadRequestException("订阅源 JSON 格式错误")
        }
        if (entries.size !in 1..500) throw BadRequestException("订阅源数量必须在 1 到 500 之间")
        val validated = entries.map { validate(user, it, false) { sources.canAddSource(user) } to it }
        return dbQuery {
            val existing = RssSources.selectAll().where { RssSources.ownerId eq user.id }.associateBy { it[RssSources.key] }
            var added = 0
            var updated = 0
            for ((source, config) in validated.distinctBy { it.first.sourceUrl }) {
                val row = existing[rssKey(source.sourceUrl)]
                if (scheduled && row?.get(RssSources.public) == true) continue
                if (scheduled && row != null) {
                    val saved = row.config()
                    config.addProperty("enabled", saved.source().enabled)
                    if (!config.has("ruleVideo")) saved["ruleVideo"]?.let { config.add("ruleVideo", it) }
                }
                writeImport(user, source, config, false)
                if (row == null) added++ else updated++
            }
            ImportResult(added, updated, 0, emptyList())
        }
    }

    suspend fun importUrl(user: UserPrincipal, url: String): Int = importQueue.run(user.id) {
        importEntries(user, sources.fetchText(plainUrl(url)), scheduled = false).let { it.added + it.updated }
    }

    internal fun prepareBackupSources(user: UserPrincipal, entries: List<JsonObject>, canAdd: Boolean) =
        entries.mapNotNull { config ->
            try {
                validate(user, config, false) { canAdd } to config
            } catch (_: ForbiddenException) {
                null
            }
        }

    suspend fun categories(user: UserPrincipal, id: Long): List<RssCategory> {
        val source = active(user, id)
        return runEngine(user.id, 30_000) { categoryList(source) }
    }

    private fun categoryList(source: RssSource): List<RssCategory> {
        val rule = source.sortUrl.orEmpty().trim()
        val text = when {
            rule.startsWith("@js:", true) -> source.evalJS(rule.drop(4))?.toString().orEmpty()
            rule.startsWith("<js>", true) && rule.endsWith("</js>", true) -> source.evalJS(rule.drop(4).dropLast(5))?.toString().orEmpty()
            else -> rule
        }
        val categories = text.split(Regex("&&|\\r?\\n")).mapNotNull { entry ->
            val url = entry.substringAfter("::", entry).trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
            RssCategory(entry.substringBefore("::", source.sourceName).trim(), url)
        }.take(100)
        return categories.ifEmpty { listOf(RssCategory(source.sourceName, source.sourceUrl)) }
    }

    suspend fun page(user: UserPrincipal, id: Long, category: Int, next: String?, access: String?, page: Int): RssPage {
        val source = active(user, id)
        if (source.singleUrl) throw BadRequestException("此订阅源是单页工具")
        val result = runEngine(user.id, 30_000) {
            val start = categoryList(source).getOrNull(category)?.url ?: throw BadRequestException("订阅分类不存在")
            val url = next?.let { checkedUrl(user, id, "page:$category:$page", it, access) } ?: start
            val res = requestUrl(source, url, page).getStrResponseAwait()
            if (!res.isSuccessful()) throw BadRequestException("下载失败: HTTP ${res.code()}")
            val body = res.body.orEmpty()
            val (articles, nextUrl) = if (source.ruleArticles.isNullOrBlank()) parseStandardRss(body, res.url) to null
            else parseRuleRss(source, body, res.url)
            val numbered = source.ruleNextPage.equals("PAGE", true)
            val following = nextUrl?.takeUnless { it == res.url }
            val followingPage = (page + 1).takeIf { page < 500 && articles.isNotEmpty() && (numbered || following != null) }
            RssPage(articles, following, following?.let { sign(user.id, id, "page:$category:$followingPage", it) }, followingPage)
        }
        if (result.articles.isEmpty()) return result
        val states = dbQuery {
            RssArticleStates.selectAll().where {
                (RssArticleStates.sourceId eq id) and (RssArticleStates.userId eq user.id) and
                    (RssArticleStates.articleKey inList result.articles.map(RssArticle::key))
            }
                .associateBy { it[RssArticleStates.articleKey] }
        }
        return result.copy(articles = result.articles.map { article ->
            val state = states[article.key]
            val validAudio = article.audio?.toHttpUrlOrNull()?.takeIf(RssVideo::validTarget)?.toString()
            article.copy(
                read = state?.get(RssArticleStates.read) == true,
                starred = state?.get(RssArticleStates.starred) == true,
                access = article.link?.takeUnless { source.ruleContent.isNullOrBlank() && source.ruleVideo.isNullOrBlank() }
                    ?.let { sign(user.id, id, "article", it) },
                audio = validAudio,
                audioAccess = validAudio?.let { sign(user.id, id, "audio", it) },
            )
        })
    }

    suspend fun audioTicket(
        user: UserPrincipal,
        id: Long,
        url: String,
        access: String?,
        title: String,
        session: RssMediaSession,
    ): RssAudioTrack {
        active(user, id)
        val target = checkedUrl(user, id, "audio", url, access)
        val parsed = target.toHttpUrlOrNull()?.takeIf(RssVideo::validTarget)
            ?: throw BadRequestException("音频地址无效")
        val expiresAt = minOf(Instant.now().epochSecond + 7200, session.expiresAt)
        val src = videoPath(user, id, parsed.toString(), expiresAt, session.version)
        return RssAudioTrack(title = title.ifBlank { parsed.pathSegments.lastOrNull().orEmpty() }, src = src, directUrl = parsed.toString())
    }

    suspend fun article(
        user: UserPrincipal,
        id: Long,
        url: String,
        access: String?,
        session: RssMediaSession? = null,
    ): RssDocument {
        val source = active(user, id)
        val target = plainUrl(url)
        if (source.ruleContent.isNullOrBlank() && source.ruleVideo.isNullOrBlank()) return RssDocument(null, target)
        checkedUrl(user, id, "article", target, access)
        return runEngine(user.id, 30_000) {
            val (rule, pageUrl) = articleRules(source, target)
            val raw = source.ruleContent?.takeIf(String::isNotBlank)?.let { rule.getString(it) }
            val doc = raw?.let(Jsoup::parseBodyFragment)
            val video = RssVideo.articleHint(source.ruleVideo, raw, doc, source.enableJs)
            val scriptPlayer = RssVideo.hasScriptPlayer(raw, doc, source.enableJs)
            val poster = if (doc != null) {
                val rawPoster = doc.selectFirst("video[poster]")?.attr("poster")?.takeIf(String::isNotBlank)
                    ?: doc.selectFirst("img[src]")?.attr("src")?.takeIf(String::isNotBlank)
                rssHttpUrl(pageUrl, rawPoster)
            } else null
            val rawAudios = if (raw != null) extractRssAudios(raw, pageUrl) else emptyList()
            val expiresAt = session?.let { minOf(Instant.now().epochSecond + 7200, it.expiresAt) }
            val audios = rawAudios.mapIndexed { idx, (label, audioUrl) ->
                val src = if (session != null && expiresAt != null) {
                    videoPath(user, id, audioUrl, expiresAt, session.version)
                } else audioUrl
                RssAudioTrack(
                    title = label.ifBlank { "Track ${idx + 1}" },
                    src = src,
                    directUrl = audioUrl,
                )
            }
            RssDocument(
                html = raw?.let { cleanRssArticleHtml(it, pageUrl, scriptPlayer) },
                url = target,
                video = video,
                poster = if (video != null || audios.isNotEmpty()) poster else null,
                audios = audios,
            )
        }
    }

    private data class ResolvedVideo(
        val target: okhttp3.HttpUrl,
        val episodes: Int,
        val hlsHint: Boolean = false,
        val episodeLabels: List<String> = emptyList(),
        val routes: List<String> = emptyList(),
        val route: Int = 1,
        val seasons: List<String> = emptyList(),
        val season: Int = 1,
        val cookies: List<okhttp3.Cookie> = emptyList(),
        val cookieOrigin: okhttp3.HttpUrl? = null,
    )

    suspend fun video(user: UserPrincipal, id: Long, selection: RssVideoSelection, session: RssMediaSession): RssVideoStream {
        val source = active(user, id)
        if (selection.episode !in 1..RssVideo.MAX_EPISODES) throw BadRequestException("订阅视频集数无效")
        if (selection.route !in 1..RssVideo.MAX_CONTROLS || selection.season !in 1..RssVideo.MAX_CONTROLS) {
            throw BadRequestException("订阅视频线路或季数无效")
        }
        val article = checkedUrl(user, id, "article", selection.url, selection.access)
        val selector = source.ruleVideo?.takeIf(String::isNotBlank)
        val resolved = runEngine(user.id, 30_000) {
            val (rule, pageUrl) = articleRules(source, article)
            val raw = if (selector == null) rule.getString(source.ruleContent) else null
            val doc = raw?.let(Jsoup::parseBodyFragment)
            val targets = if (selector != null) RssVideo.targets(rule, selector, pageUrl)
                else doc?.let { RssVideo.embeddedTargets(it, pageUrl) }.orEmpty()
            if (targets.isNotEmpty()) {
                val selected = targets.getOrNull(selection.episode - 1) ?: throw BadRequestException("订阅视频集数无效")
                return@runEngine ResolvedVideo(selected, targets.size)
            }
            if (selector != null) throw BadRequestException("订阅源未返回可播放的视频")
            if (!RssVideo.hasScriptPlayer(raw, doc, source.enableJs) || raw == null) {
                throw BadRequestException("此订阅源需要配置媒体规则")
            }
            val player = legacyPlayer ?: throw BadRequestException("未配置默认浏览器，无法解析旧版订阅视频")
            val base = pageUrl.toHttpUrlOrNull() ?: throw BadRequestException("链接无效")
            val userAgent = source.getHeaderMap().entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            val playback = player.resolve(
                RssPlayerBrowser.Page(base, raw, source.loadWithBaseUrl, source.preloadJs, source.injectJs, userAgent),
                episode = selection.episode,
                route = selection.route,
                season = selection.season,
            ) ?: throw BadRequestException("未能解析旧版订阅播放器")
            if (selection.episode > playback.episodes) throw BadRequestException("订阅视频集数无效")
            val selected = RssVideo.legacyTarget(base, playback.url)
                ?: throw BadRequestException(playback.message?.takeIf(String::isNotBlank) ?: "未能解析旧版订阅播放器")
            ResolvedVideo(
                target = selected,
                episodes = playback.episodes,
                hlsHint = playback.hlsHint,
                episodeLabels = playback.episodeLabels,
                routes = playback.routes,
                route = playback.route,
                seasons = playback.seasons,
                season = playback.season,
                cookies = playback.cookies,
                cookieOrigin = playback.cookieOrigin,
            )
        }
        val mediaHeaders = RssVideo.safeMediaHeaders(source)
        val expiresAt = minOf(Instant.now().epochSecond + 7200, session.expiresAt)
        val cookieEntry = resolved.cookieOrigin?.takeIf { resolved.cookies.isNotEmpty() }
            ?.let { EphemeralMediaCookies(it, resolved.cookies, expiresAt) }
        val cookieKey = if (!selection.direct && cookieEntry != null) storeEphemeralCookies(user.id, id, cookieEntry) else null
        val src = if (selection.direct) resolved.target.toString()
            else videoPath(user, id, resolved.target.toString(), expiresAt, session.version, cookieKey)
        return RssVideoStream(
            src = src,
            episodes = resolved.episodes,
            hls = RssVideo.playbackIsHls(resolved.target, selection.direct, resolved.hlsHint, mediaHeaders, cookieEntry),
            episodeLabels = resolved.episodeLabels,
            routes = resolved.routes,
            route = resolved.route,
            seasons = resolved.seasons,
            season = resolved.season,
        )
    }

    internal suspend fun openMedia(id: Long, ticket: RssMediaTicket, range: String?, users: UserService): AudioService.Upstream {
        val (userId, version, expiresAt, target, proof, cookieKey) = ticket
        if (expiresAt <= Instant.now().epochSecond) throw ForbiddenException("订阅视频地址已过期")
        val url = target.toHttpUrlOrNull()?.takeIf(RssVideo::validTarget) ?: throw ForbiddenException()
        val expected = sign(userId, id, videoScope(expiresAt, version, cookieKey), url.toString())
        if (!MessageDigest.isEqual(proof.toByteArray(), expected.toByteArray())) throw ForbiddenException()
        val account = users.findActive(userId)?.takeIf { it.tokenVersion == version } ?: throw ForbiddenException()
        val user = UserPrincipal(account.id, account.username, account.role)
        val source = active(user, id)
        val cookieEntry = lookupEphemeralCookies(userId, id, cookieKey)
        return RssVideo.open(url, range, RssVideo.safeMediaHeaders(source), cookieEntry) {
            videoPath(user, id, it.toString(), expiresAt, version, cookieKey)
        }
    }

    private suspend fun articleRules(source: RssSource, target: String): Pair<AnalyzeRule, String> {
        val res = requestUrl(source, target).getStrResponseAwait()
        if (!res.isSuccessful()) throw BadRequestException("下载失败: HTTP ${res.code()}")
        return AnalyzeRule(source = source).setCoroutineContext(coroutineContext).setContent(res.body, res.url).apply {
            setRedirectUrl(res.url)
        } to res.url
    }

    private fun videoScope(expiresAt: Long, version: Int, cookieKey: String? = null): String =
        if (cookieKey.isNullOrBlank()) "media:$version:$expiresAt" else "media:$version:$expiresAt:$cookieKey"

    private fun videoPath(
        user: UserPrincipal,
        id: Long,
        url: String,
        expiresAt: Long,
        version: Int,
        cookieKey: String? = null,
    ): String =
        okhttp3.HttpUrl.Builder().scheme("http").host("localhost").encodedPath("/api/rss/$id/media")
            .addQueryParameter("u", url).addQueryParameter("expires", expiresAt.toString())
            .addQueryParameter("sig", sign(user.id, id, videoScope(expiresAt, version, cookieKey), url))
            .addQueryParameter("uid", user.id.toString()).addQueryParameter("ver", version.toString())
            .apply { if (!cookieKey.isNullOrBlank()) addQueryParameter("ck", cookieKey) }
            .build().let { "${it.encodedPath}?${it.encodedQuery}" }

    suspend fun single(user: UserPrincipal, id: Long, category: Int): RssDocument {
        val source = active(user, id)
        if (!source.singleUrl) throw BadRequestException("此订阅源不是单页工具")
        return runEngine(user.id, 30_000) {
            val entry = categoryList(source).getOrNull(category)?.url ?: throw BadRequestException("订阅分类不存在")
            val url = if (io.legado.web.security.ScriptUrls.hasScript(entry) && !dataHtml.containsMatchIn(entry)) {
                AnalyzeUrl(entry, baseUrl = source.sourceUrl, source = source, coroutineContext = coroutineContext,
                    hasLoginHeader = false).url
            } else entry
            val external = rssHttpUrl(source.sourceUrl, url)
            val inline = dataHtml.find(url)?.let { match ->
                val payload = url.substring(match.range.last + 1)
                try {
                    if (match.groupValues[1].isNotEmpty()) Base64.getDecoder().decode(payload).toString(Charsets.UTF_8)
                    else URLDecoder.decode(payload.replace("+", "%2B"), Charsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    throw BadRequestException("单页工具内容格式错误")
                }
            }
            val html = (inline ?: source.startHtml?.takeIf(String::isNotBlank))?.let { cleanRssHtml(it, external.orEmpty()) }
            val imports = html?.let { org.jsoup.Jsoup.parseBodyFragment(it).select("a[href]") }.orEmpty().asSequence()
                .filter { it.attr("href").startsWith("legado://import/", true) }
                .map { RssImportLink(it.text(), it.attr("href")) }.distinctBy { it.url }.take(100).toList()
            RssDocument(html, external, imports)
        }
    }

    suspend fun updateState(user: UserPrincipal, id: Long, request: RssUpdate) {
        val article = request.article
        if (!article.isValidSnapshot()) throw BadRequestException("文章无效")
        val html = if (request.starred) cleanRssHtml(article.html, "") else ""
        if (html.length > MAX_RSS_ARTICLE_HTML) throw BadRequestException("文章无效")
        val snapshot = article.copy(html = html, read = request.read, starred = request.starred, audioAccess = null)
        val json = GSON.toJson(snapshot)
        dbQuery {
            find(user, id)
            RssArticleStates.upsert {
                it[userId] = user.id
                it[sourceId] = id
                it[articleKey] = article.key
                it[read] = request.read
                it[starred] = request.starred
                it[this.article] = json
            }
        }
    }

    suspend fun favorites(user: UserPrincipal): List<RssSavedArticle> = dbQuery {
        RssArticleStates.join(RssSources, JoinType.INNER, additionalConstraint = {
            RssArticleStates.sourceId eq RssSources.id
        }).selectAll().where {
            (RssArticleStates.userId eq user.id) and (RssArticleStates.starred eq true) and visible(user)
        }.map { row ->
            val sid = row[RssArticleStates.sourceId]
            val art = GSON.fromJson(row[RssArticleStates.article], RssArticle::class.java)
            val validAudio = art.audio?.toHttpUrlOrNull()?.takeIf(RssVideo::validTarget)?.toString()
            RssSavedArticle(sid, art.copy(audio = validAudio, audioAccess = validAudio?.let { sign(user.id, sid, "audio", it) }))
        }
    }

    private fun plainUrl(url: String): String = url.trim().toHttpUrlOrNull()?.toString()
        ?.takeUnless { io.legado.web.security.ScriptUrls.hasScript(url) || url.contains(",{") }
        ?: throw BadRequestException("链接无效")

    private suspend fun requestUrl(source: RssSource, rule: String, page: Int? = null): AnalyzeUrl =
        AnalyzeUrl(rule, page = page, baseUrl = source.sourceUrl, source = source,
            coroutineContext = coroutineContext, hasLoginHeader = false).apply {
            // OkHttp clears Authorization on a cross-origin redirect. Other login headers
            // stay in the source context for rules that explicitly need them.
            if ('{' in rule || io.legado.web.security.ScriptUrls.hasScript(rule)) return@apply
            val origin = source.sourceUrl.toHttpUrlOrNull() ?: return@apply
            val target = url.toHttpUrlOrNull() ?: return@apply
            if (origin.scheme != target.scheme || origin.host != target.host || origin.port != target.port) return@apply
            val auth = source.getLoginHeaderMap()?.entries?.firstOrNull { it.key.equals("Authorization", true) } ?: return@apply
            if (headerMap.keys.none { it.equals("Authorization", true) }) headerMap["Authorization"] = auth.value
        }

    private fun sign(userId: Long, id: Long, scope: String, url: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(signingKey) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("rss|$userId|$id|$scope|$url".toByteArray()))
    }

    private fun checkedUrl(user: UserPrincipal, id: Long, scope: String, url: String, access: String?): String {
        val target = plainUrl(url)
        if (access == null || !MessageDigest.isEqual(access.toByteArray(), sign(user.id, id, scope, target).toByteArray())) {
            throw ForbiddenException()
        }
        return target
    }

    companion object {
        private val plainFields = setOf("sourceUrl", "sourceName", "sourceGroup", "sourceIcon", "sourceComment", "enabled", "customOrder", "lastUpdateTime", "singleUrl")
    }
}
