package io.legado.web.service
import org.jetbrains.exposed.v1.jdbc.select

import com.google.gson.JsonParser
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BookSource
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.GSON
import io.legado.app.utils.Utf8BomUtils
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.web.engine.runEngine
import kotlin.coroutines.coroutineContext
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.db.BookSources
import io.legado.web.db.Books
import io.legado.web.db.SourceSubscriptionItems
import io.legado.web.db.SourceSubscriptions
import io.legado.web.db.Users
import io.legado.web.security.ScriptUrls
import io.legado.web.db.UserSourcePrefs
import io.legado.web.db.dbQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.concurrent.ConcurrentHashMap

private const val MAX_URL_IMPORT_BYTES = 16 * 1024 * 1024

data class SourceSummary(
    val id: Long,
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String?,
    val bookSourceType: Int,
    /** 当前用户视角下是否启用 */
    val enabled: Boolean,
    val enabledExplore: Boolean,
    val hasExplore: Boolean,
    val hasLogin: Boolean,
    val customOrder: Int,
    val respondTime: Long,
    val isPublic: Boolean,
    val owned: Boolean,
    val canEdit: Boolean,
    val ownerId: Long,
    val ownerUsername: String,
    /** 包含这个书源的订阅名（可能多个，按名称排序）；空表示不是从订阅导入的 */
    val subscriptionNames: List<String>,
    val bookSourceComment: String?,
    val lastUpdateTime: Long,
)

/** 分组改名/删除结果：changed 为已修改的书源数，skipped 为无权修改的公共书源数 */
data class GroupChangeResult(val changed: Int, val skipped: Int)

/** 带数据库 id 的书源 */
data class StoredSource(val id: Long, val ownerId: Long, val isPublic: Boolean, val source: BookSource)

/** 导入预览的一条：status 为 new（新增）、update（比已有的新）、exists（已有，不比已有的新） */
data class ImportPreviewItem(
    val name: String,
    val url: String,
    val group: String?,
    val status: String,
    val json: String,
)

data class ImportResult(val added: Int, val updated: Int, val failed: Int, val errors: List<String>)

internal fun String.truncateStorageKey(length: Int): String {
    if (this.length <= length) return this
    // A partial surrogate pair cannot be written by the PostgreSQL JDBC driver.
    val end = if (this[length - 1].isHighSurrogate() && this[length].isLowSurrogate()) length - 1 else length
    return substring(0, end)
}

internal fun sourceUrlKey(url: String): String = url.truncateStorageKey(1024)

class SourceService(
    private val settings: SettingService,
    private val userService: UserService,
    private val searchCache: SearchResultCache = SearchResultCache(),
) {

    /** 解析后的书源缓存（id -> 更新时间 + 对象），避免每次都解析 JSON */
    private val parsedCache = ConcurrentHashMap<Long, Pair<Long, BookSource>>()

    /**
     * 前端传回、要交给引擎的网址（书籍、目录、封面、发现分类、图片）：带脚本的必须是服务器交给过这个用户的，
     * 或者已经在他的书架里（见 [ScriptUrls]）。能添加书源的用户本来就可以写 js，不检查
     */
    suspend fun requireTrustedUrls(user: UserPrincipal, vararg urls: String?) {
        val risky = urls.filterNotNull().filter { ScriptUrls.hasScript(it) && !ScriptUrls.isRemembered(user.id, it) }
        if (risky.isEmpty() || canAddSource(user)) return
        val known = dbQuery {
            risky.all { u ->
                Books.selectAll().where {
                    (Books.userId eq user.id) and ((Books.bookUrl eq u) or (Books.tocUrl eq u) or (Books.coverUrl eq u) or (Books.customCoverUrl eq u))
                }.limit(1).any()
            }
        }
        if (!known) throw ForbiddenException("网址中含有脚本，只能使用书源返回的网址")
    }

    fun canAddSource(user: UserPrincipal): Boolean =
        user.isAdmin || settings.getBool(SettingService.ALLOW_USER_SOURCES) ||
            userService.findActive(user.id)?.canAddSource == true

    private fun ResultRow.canEdit(user: UserPrincipal) =
        !this[BookSources.isPublic] && this[BookSources.ownerId] == user.id

    private fun ResultRow.toSource(): BookSource {
        val id = this[BookSources.id].value
        val ts = this[BookSources.lastUpdateTime]
        parsedCache[id]?.let { if (it.first == ts) return it.second.copy().also { source -> source.runtimeId = id } }
        val src = GSON.fromJsonObject<BookSource>(this[BookSources.json]).getOrNull()
            ?: BookSource(bookSourceUrl = this[BookSources.url], bookSourceName = this[BookSources.name])
        parsedCache[id] = ts to src
        return src.copy().also { it.runtimeId = id }
    }

    private fun visibleOp(user: UserPrincipal) =
        (BookSources.ownerId eq user.id) or (BookSources.isPublic eq true)

    suspend fun list(user: UserPrincipal, management: Boolean = false, withSubscriptionNames: Boolean = true): List<SourceSummary> = dbQuery {
        val prefs = UserSourcePrefs.selectAll().where { UserSourcePrefs.userId eq user.id }
            .associate { it[UserSourcePrefs.sourceId] to it[UserSourcePrefs.enabled] }
        val rows = BookSources.select(BookSources.columns - BookSources.json)
            .where { visibleOp(user) }
            .orderBy(BookSources.customOrder to SortOrder.ASC, BookSources.id to SortOrder.ASC)
            .toList()
        // 添加者姓名一次取出，避免每条书源再查一次用户
        val ownerIds = rows.map { it[BookSources.ownerId] }.distinct()
        val ownerNames = if (ownerIds.isEmpty()) emptyMap() else Users.select(Users.id, Users.username)
            .where { Users.id inList ownerIds }
            .associate { it[Users.id].value to it[Users.username] }
        // 订阅名一次联表取出：同一书源可能被多个订阅包含，按名称排序后全部返回
        val sourceIds = rows.map { it[BookSources.id].value }
        val subscriptionNames = if (!withSubscriptionNames || sourceIds.isEmpty()) emptyMap() else {
            SourceSubscriptionItems
                .join(SourceSubscriptions, JoinType.INNER, additionalConstraint = { SourceSubscriptionItems.subscriptionId eq SourceSubscriptions.id })
                .select(SourceSubscriptionItems.sourceId, SourceSubscriptions.name)
                .where { SourceSubscriptionItems.sourceId inList sourceIds }
                .groupBy({ it[SourceSubscriptionItems.sourceId] }) { it[SourceSubscriptions.name] }
                .mapValues { (_, names) -> names.sorted() }
        }
        // 同一 url 用户自己的优先
        val ownUrls = rows.filter { it[BookSources.ownerId] == user.id && !it[BookSources.isPublic] }.map { it[BookSources.url] }.toSet()
        rows.filter { management || !it[BookSources.isPublic] || it[BookSources.url] !in ownUrls }
            .map { it.toSummary(user, prefs, ownerNames, subscriptionNames) }
    }

    private fun ResultRow.toSummary(user: UserPrincipal, prefs: Map<Long, Boolean>, ownerNames: Map<Long, String>,
        subscriptionNames: Map<Long, List<String>>): SourceSummary {
        val id = this[BookSources.id].value
        val owned = this[BookSources.ownerId] == user.id && !this[BookSources.isPublic]
        val enabled = if (owned) this[BookSources.enabled] else (prefs[id] ?: this[BookSources.enabled])
        return SourceSummary(
            id = id,
            bookSourceUrl = this[BookSources.url],
            bookSourceName = this[BookSources.name],
            bookSourceGroup = this[BookSources.groupName],
            bookSourceType = this[BookSources.type],
            enabled = enabled,
            enabledExplore = this[BookSources.enabledExplore],
            hasExplore = this[BookSources.hasExplore],
            hasLogin = this[BookSources.hasLogin],
            customOrder = this[BookSources.customOrder],
            respondTime = this[BookSources.respondTime],
            isPublic = this[BookSources.isPublic],
            owned = owned,
            canEdit = canEdit(user),
            ownerId = this[BookSources.ownerId],
            ownerUsername = ownerNames[this[BookSources.ownerId]].orEmpty(),
            subscriptionNames = subscriptionNames[id].orEmpty(),
            bookSourceComment = this[BookSources.comment]?.take(500),
            lastUpdateTime = this[BookSources.lastUpdateTime],
        )
    }

    /** 当前用户启用的书源（用于搜索） */
    suspend fun enabledSources(user: UserPrincipal, group: String? = null, ids: Set<Long>? = null): List<StoredSource> {
        val list = list(user, withSubscriptionNames = false).filter { s ->
            s.enabled &&
                (ids == null || s.id in ids) &&
                (group.isNullOrBlank() || s.bookSourceGroup?.split(Regex("[,;，；]"))
                    ?.map { it.trim() }?.contains(group) == true)
        }
        if (list.isEmpty()) return emptyList()
        val idSet = list.map { it.id }
        return dbQuery {
            BookSources.selectAll().where { BookSources.id inList idSet }
                .map { StoredSource(it[BookSources.id].value, it[BookSources.ownerId], it[BookSources.isPublic], it.toSource()) }
        }.sortedBy { idSet.indexOf(it.id) }
    }

    suspend fun get(user: UserPrincipal, id: Long): StoredSource = dbQuery {
        val row = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull()
            ?: throw NotFoundException("书源不存在")
        if (row[BookSources.ownerId] != user.id && !row[BookSources.isPublic] && !user.isAdmin) {
            throw ForbiddenException()
        }
        StoredSource(id, row[BookSources.ownerId], row[BookSources.isPublic], row.toSource())
    }

    /**
     * 根据书源地址查找当前用户可用的书源（优先用户自己的）
     */
    suspend fun findByUrl(user: UserPrincipal, url: String): StoredSource? = dbQuery {
        BookSources.selectAll()
            .where { (BookSources.url eq sourceUrlKey(url)) and visibleOp(user) }
            .sortedByDescending { it[BookSources.ownerId] == user.id && !it[BookSources.isPublic] }
            .firstOrNull()
            ?.let { StoredSource(it[BookSources.id].value, it[BookSources.ownerId], it[BookSources.isPublic], it.toSource()) }
    }

    fun parseSources(text: String): List<BookSource> {
        val trimmed = text.trim().removePrefix("﻿")
        if (trimmed.isEmpty()) throw BadRequestException("内容为空")
        val element = kotlin.runCatching { JsonParser.parseString(trimmed) }.getOrElse {
            throw BadRequestException("JSON 格式错误: ${it.message}")
        }
        val list = when {
            element.isJsonArray -> GSON.fromJsonArray<BookSource>(trimmed).getOrElse {
                // 逐个解析，跳过坏数据
                element.asJsonArray.mapNotNull { e ->
                    kotlin.runCatching { GSON.fromJson(e, BookSource::class.java) }.getOrNull()
                }
            }
            element.isJsonObject -> listOfNotNull(GSON.fromJsonObject<BookSource>(trimmed).getOrNull())
            else -> emptyList()
        }
        return list.filter { it.bookSourceUrl.isNotBlank() && it.bookSourceName.isNotBlank() }
    }

    internal suspend fun fetchBookSourceImportText(user: UserPrincipal, url: String): String {
        if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
        return fetchText(url)
    }

    suspend fun fetchText(url: String): String = fetchText(url, MAX_URL_IMPORT_BYTES)

    internal suspend fun fetchText(url: String, maxBytes: Int): String = withContext(Dispatchers.IO) {
        val target = url.trim().toHttpUrlOrNull() ?: throw BadRequestException("链接无效")
        okHttpClient.newCallResponse { url(target) }.use { res ->
            if (!res.isSuccessful) throw BadRequestException("下载失败: HTTP ${res.code}")
            val body = res.body
            val bytes = body.readBounded(maxBytes) { throw BadRequestException("下载内容过大") }
            val clean = Utf8BomUtils.removeUTF8BOM(bytes)
            if (clean.isEmpty()) throw BadRequestException("下载内容为空")
            val charset = body.contentType()?.charset() ?: charset(EncodingDetect.getHtmlEncode(clean))
            String(clean, charset)
        }
    }

    /**
     * 与阅读 App 的导入逻辑一致：JSON 为普通书源；否则按纯 JS 单文件书源解析
     */
    suspend fun parseAny(user: UserPrincipal, text: String): List<BookSource> {
        val trimmed = text.trim().removePrefix("﻿")
        if (trimmed.isJsonObject() || trimmed.isJsonArray()) return parseSources(trimmed)
        if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
        return try {
            listOf(runEngine(user.id, 30_000) { JsSourceConfig.extract(trimmed, coroutineContext) })
        } catch (e: Exception) {
            throw BadRequestException("格式错误：既不是书源 JSON，也不是有效的 JS 书源（${e.message}）")
        }
    }

    suspend fun importFromUrl(
        user: UserPrincipal,
        url: String,
        isPublic: Boolean,
        groupMode: String = "keep",
        customGroup: String? = null,
    ): ImportResult {
        val text = fetchBookSourceImportText(user, url)
        val parsed = parseAny(user, text)
        applyGroupPolicy(parsed, groupMode, customGroup)
        return import(user, parsed, isPublic)
    }

    /** 校验并规范化导入/订阅分组策略：keep（保留原分组）/ replace（替换为统一分组）/ clear（清空原分组） */
    fun normalizeGroupPolicy(groupMode: String?, customGroup: String?): Pair<String, String?> {
        val mode = groupMode?.trim()?.lowercase().orEmpty().ifEmpty { "keep" }
        if (mode !in setOf("keep", "replace", "clear")) throw BadRequestException("分组策略无效")
        val group = customGroup?.trim()?.takeIf { it.isNotEmpty() }?.take(255)
        if (group != null && group.contains(AppPattern.splitGroupRegex)) {
            throw BadRequestException("分组名不能包含逗号或分号")
        }
        return mode to if (mode == "replace") group else null
    }

    fun applyGroupPolicy(
        sources: List<BookSource>,
        groupMode: String?,
        customGroup: String?,
        fallbackGroup: String? = null,
    ) {
        val (mode, group) = normalizeGroupPolicy(groupMode, customGroup)
        when (mode) {
            "clear" -> sources.forEach { it.bookSourceGroup = null }
            "replace" -> {
                val target = group ?: fallbackGroup?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw BadRequestException("分组名不能为空")
                sources.forEach { it.bookSourceGroup = target }
            }
        }
    }

    /**
     * 导入前预览（与 App 的导入弹窗一致）：列出每个书源是新增、更新还是已有，由用户勾选后再导入
     */
    suspend fun previewImport(user: UserPrincipal, sources: List<BookSource>): List<ImportPreviewItem> {
        if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
        val urls = sources.map { sourceUrlKey(it.bookSourceUrl) }.distinct()
        val existing = dbQuery {
            // 分批查询，避免书源很多时超出 SQL 参数个数上限
            urls.chunked(500).flatMap { part ->
                BookSources.selectAll().where { (BookSources.ownerId eq user.id) and (BookSources.isPublic eq false) and (BookSources.url inList part) }
                    .map { it[BookSources.url] to it.toSource().lastUpdateTime }
            }.toMap()
        }
        return sources.map { src ->
            val old = existing[sourceUrlKey(src.bookSourceUrl)]
            val status = when {
                old == null -> "new"
                src.lastUpdateTime > old -> "update"
                else -> "exists"
            }
            ImportPreviewItem(src.bookSourceName, src.bookSourceUrl, src.bookSourceGroup, status, sourceJson(src))
        }
    }

    suspend fun import(user: UserPrincipal, sources: List<BookSource>, isPublic: Boolean?): ImportResult {
        if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
        val context = currentCoroutineContext()
        val (result, changedIds) = dbQuery {
            val changed = mutableSetOf<Long>()
            val result = writeImport(this, user.id, sources, changed, continueOnFailure = true) { context.ensureActive() }
            result to changed
        }
        invalidateSearch(changedIds)
        return result
    }

    fun invalidateSearch(sourceIds: Collection<Long>) = sourceIds.forEach(searchCache::invalidateSource)

    /**
     * 只写库，必须在调用方的事务里执行，权限由调用方先校验。
     * 搜索缓存要等事务提交后再用 [invalidateSearch] 清除：提交前清除时，并发搜索会在提交前把旧结果重新写回缓存。
     */
    internal fun writeImport(
        transaction: JdbcTransaction,
        userId: Long,
        sources: List<BookSource>,
        changedIds: MutableSet<Long>,
        continueOnFailure: Boolean,
        checkActive: () -> Unit,
    ): ImportResult {
        var added = 0
        var updated = 0
        var failed = 0
        val errors = mutableListOf<String>()
        val existing = BookSources.selectAll().where { (BookSources.ownerId eq userId) and (BookSources.isPublic eq false) }
            .associate { it[BookSources.url] to it[BookSources.id].value }
            .toMutableMap()
        for (src in sources) {
            checkActive()
            val key = sourceUrlKey(src.bookSourceUrl)
            val oldId = existing[key]
            // A PostgreSQL statement failure aborts the transaction until the savepoint is rolled back.
            val connection = transaction.connection
            val savepoint = if (continueOnFailure) connection.setSavepoint("source_import_record") else null
            val id = try {
                src.proxyMode = runCatching { checkProxyMode(src.proxyMode) }.getOrNull()
                if (oldId == null) insertSource(userId, src, false)
                else oldId.also { writeSource(it, src, false) }
            } catch (e: Exception) {
                if (savepoint == null || e is CancellationException) throw e
                connection.rollback(savepoint)
                connection.releaseSavepoint(savepoint)
                failed++
                if (errors.size < 20) errors.add("${src.bookSourceName}: ${e.message}")
                continue
            }
            if (savepoint != null) connection.releaseSavepoint(savepoint)
            existing[key] = id
            changedIds.add(id)
            if (oldId == null) added++ else updated++
        }
        return ImportResult(added, updated, failed, errors)
    }

    private fun sourceJson(src: BookSource): String = GSON.toJson(src)

    private fun insertSource(ownerId: Long, src: BookSource, public: Boolean): Long {
        val now = System.currentTimeMillis()
        if (src.lastUpdateTime == 0L) src.lastUpdateTime = now
        return BookSources.insertAndGetId {
            it[BookSources.ownerId] = ownerId
            it[url] = sourceUrlKey(src.bookSourceUrl)
            it[createdAt] = now
            fill(it, src, public)
        }.value
    }

    private fun writeSource(id: Long, src: BookSource, public: Boolean?) {
        val previous = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull()?.toSource()
        BookSources.update({ BookSources.id eq id }) {
            it[url] = sourceUrlKey(src.bookSourceUrl)
            fill(it, src, public)
        }
        if (previous != null && (previous.jsLib != src.jsLib || previous.getKey() != src.getKey())) {
            org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager.current().clearJsLibAfterCommit(BookSource::class.java, id)
        }
        parsedCache.remove(id)
    }

    private fun fill(
        it: org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>,
        src: BookSource,
        public: Boolean?
    ) {
        it[BookSources.name] = src.bookSourceName.take(255)
        it[BookSources.groupName] = src.bookSourceGroup?.take(255)
        it[BookSources.type] = src.bookSourceType
        it[BookSources.enabled] = src.enabled
        it[BookSources.enabledExplore] = src.enabledExplore
        it[BookSources.hasExplore] = !src.exploreUrl.isNullOrBlank()
        it[BookSources.hasLogin] = !src.loginUrl.isNullOrBlank() || !src.loginUi.isNullOrBlank()
        it[BookSources.customOrder] = src.customOrder
        it[BookSources.weight] = src.weight
        it[BookSources.respondTime] = src.respondTime
        it[BookSources.comment] = src.bookSourceComment
        it[BookSources.json] = sourceJson(src)
        it[BookSources.lastUpdateTime] = System.currentTimeMillis()
        public?.let { p -> it[BookSources.isPublic] = p }
    }

    /**
     * 保存（新建或修改）书源
     */
    suspend fun save(user: UserPrincipal, id: Long?, input: BookSource, isPublic: Boolean?): Long {
        // 先校验权限再执行脚本
        if (id == null) {
            if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
        } else {
            val row = dbQuery { BookSources.selectAll().where { BookSources.id eq id }.firstOrNull() }
                ?: throw NotFoundException("书源不存在")
            if (!row.canEdit(user)) throw ForbiddenException("只能修改自己的书源")
        }
        // 纯 JS 书源：以脚本为准重新解析配置，保留启用状态、排序等用户设置
        val src = if (input.isJsSource()) {
            val script = input.mainJs!!
            try {
                runEngine(user.id, 30_000) { JsSourceConfig.extract(script, coroutineContext) }
                    .also { io.legado.app.model.jsSource.JsSourceUpsert.preserveUserState(it, input) }
            } catch (e: Exception) {
                throw BadRequestException("JS 书源解析失败: ${e.message}")
            }
        } else input
        if (src.bookSourceUrl.isBlank()) throw BadRequestException("书源地址不能为空")
        if (src.bookSourceName.isBlank()) throw BadRequestException("书源名称不能为空")
        src.proxyMode = checkProxyMode(src.proxyMode)
        val savedId = dbQuery {
            if (id == null) {
                if (!canAddSource(user)) throw ForbiddenException("管理员未开放用户添加书源")
                val dup = BookSources.selectAll()
                    .where { (BookSources.ownerId eq user.id) and (BookSources.isPublic eq false) and (BookSources.url eq sourceUrlKey(src.bookSourceUrl)) }
                    .firstOrNull()
                if (dup != null) {
                    writeSource(dup[BookSources.id].value, src, false)
                    dup[BookSources.id].value
                } else {
                    insertSource(user.id, src, false)
                }
            } else {
                val row = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull()
                    ?: throw NotFoundException("书源不存在")
                if (!row.canEdit(user)) throw ForbiddenException("只能修改自己的书源")
                writeSource(id, src, false)
                id
            }
        }
        searchCache.invalidateSource(savedId)
        return savedId
    }

    /** 书源的代理设置：空 = 按网站使用管理员设置的代理，direct = 不使用代理 */
    private fun checkProxyMode(mode: String?): String? {
        val m = mode?.trim().orEmpty()
        if (m.isEmpty()) return null
        if (m != io.legado.web.security.ProxyResolver.MODE_DIRECT) throw BadRequestException("代理设置只能是空或 direct：$m")
        return m
    }

    suspend fun delete(user: UserPrincipal, ids: List<Long>) {
        dbQuery {
            ids.forEach { id ->
                val row = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull() ?: return@forEach
                if (!row.canEdit(user)) throw ForbiddenException("只能删除自己的书源")
                BookSources.deleteWhere { BookSources.id eq id }
                clearJsLibAfterCommit(BookSource::class.java, id)
                UserSourcePrefs.deleteWhere { UserSourcePrefs.sourceId eq id }
                SourceSubscriptionItems.deleteWhere { SourceSubscriptionItems.sourceId eq id }
                parsedCache.remove(id)
            }
        }
        ids.forEach(searchCache::invalidateSource)
    }

    suspend fun removePublic(user: UserPrincipal, ids: List<Long>) {
        if (!user.isAdmin) throw ForbiddenException()
        if (ids.isEmpty()) throw BadRequestException("请先勾选书源")
        val targets = ids.distinct()
        dbQuery {
            lockPublicSources()
            for (part in targets.chunked(500)) {
                val removed = BookSources.deleteWhere { (BookSources.id inList part) and (BookSources.isPublic eq true) }
                if (removed != part.size) throw BadRequestException("所选公共书源已变化，请刷新后重试")
                part.forEach { clearJsLibAfterCommit(BookSource::class.java, it) }
                UserSourcePrefs.deleteWhere { sourceId inList part }
                SourceSubscriptionItems.deleteWhere { sourceId inList part }
            }
        }
        targets.forEach { id ->
            parsedCache.remove(id)
            searchCache.invalidateSource(id)
        }
    }

    // 发布和移除必须串行，否则覆盖同步可能基于已经失效的预览写入。
    private fun JdbcTransaction.lockPublicSources() {
        exec("UPDATE settings SET value=value WHERE key='public_source_snapshots_v1'")
    }

    data class PublicSyncRequest(val ids: List<Long> = emptyList(), val mode: String = "incremental", val revision: String? = null)
    data class PublicSyncItem(val name: String, val url: String, val action: String)
    data class PublicSyncPreview(val added: Int, val updated: Int, val removed: Int, val unchanged: Int, val revision: String, val items: List<PublicSyncItem>)

    /** 发布公共副本时带上来源订阅，公共列表也能显示订阅名而不是发布者；以本次发布者的关联为准 */
    private fun copySubscriptionLinks(fromSourceId: Long, toSourceId: Long) {
        if (fromSourceId == toSourceId) return
        val links = SourceSubscriptionItems.select(SourceSubscriptionItems.subscriptionId)
            .where { SourceSubscriptionItems.sourceId eq fromSourceId }
            .map { it[SourceSubscriptionItems.subscriptionId] }.distinct()
        SourceSubscriptionItems.deleteWhere { SourceSubscriptionItems.sourceId eq toSourceId }
        if (links.isNotEmpty()) SourceSubscriptionItems.batchInsert(links) { subscriptionId ->
            this[SourceSubscriptionItems.subscriptionId] = subscriptionId
            this[SourceSubscriptionItems.sourceId] = toSourceId
        }
    }

    suspend fun syncPublic(user: UserPrincipal, request: PublicSyncRequest, apply: Boolean): PublicSyncPreview {
        if (!user.isAdmin) throw ForbiddenException()
        if (request.mode !in setOf("incremental", "overwrite")) throw BadRequestException("同步方式无效")
        val changed = mutableSetOf<Long>()
        val result = dbQuery {
            lockPublicSources()
            val rows = BookSources.selectAll().orderBy(BookSources.id).toList()
            val selected = rows.filter { it[BookSources.id].value in request.ids }
            if (selected.size != request.ids.distinct().size || selected.any { !it.canEdit(user) }) throw ForbiddenException("只能同步自己的私有书源")
            val published = rows.filter { it[BookSources.isPublic] }
            val revision = java.security.MessageDigest.getInstance("SHA-256").digest(
                rows.joinToString("\n") { "${it[BookSources.id]}:${it[BookSources.lastUpdateTime]}:${it[BookSources.json]}" }.toByteArray()
            ).joinToString("") { "%02x".format(it) }
            if (apply && request.revision != revision) throw BadRequestException("书源已变化，请重新预览")
            val byUrl = published.groupBy { it[BookSources.url] }
            // 只改了所属订阅时 JSON 相同，也要算作更新，否则公共副本上的订阅名一直是旧的
            val linkIds = (selected + published).map { it[BookSources.id].value }
            val links = SourceSubscriptionItems.selectAll().where { SourceSubscriptionItems.sourceId inList linkIds }
                .groupBy({ it[SourceSubscriptionItems.sourceId] }, { it[SourceSubscriptionItems.subscriptionId] })
                .mapValues { it.value.toSet() }
            fun differs(target: ResultRow, row: ResultRow) = target[BookSources.json] != row[BookSources.json] ||
                links[target[BookSources.id].value].orEmpty() != links[row[BookSources.id].value].orEmpty()
            val urls = selected.map { it[BookSources.url] }.toSet()
            val removed = if (request.mode == "overwrite") published.filter { it[BookSources.url] !in urls } else emptyList()
            var added = 0
            var updated = 0
            var unchanged = 0
            val items = mutableListOf<PublicSyncItem>()
            for (row in selected) {
                val targets = byUrl[row[BookSources.url]].orEmpty()
                if (targets.isEmpty()) {
                    items.add(PublicSyncItem(row[BookSources.name], row[BookSources.url], "add"))
                    added++
                    if (apply) {
                        val newId = insertSource(user.id, row.toSource(), true)
                        copySubscriptionLinks(row[BookSources.id].value, newId)
                        changed.add(newId)
                    }
                } else {
                    val stale = targets.any { differs(it, row) }
                    items.add(PublicSyncItem(row[BookSources.name], row[BookSources.url], if (stale) "update" else "unchanged"))
                    if (stale) updated++ else unchanged++
                    if (apply) targets.forEach { target ->
                        if (differs(target, row)) {
                            val id = target[BookSources.id].value
                            writeSource(id, row.toSource(), true)
                            copySubscriptionLinks(row[BookSources.id].value, id)
                            changed.add(id)
                        }
                    }
                }
            }
            if (apply) removed.forEach { row ->
                val id = row[BookSources.id].value
                BookSources.deleteWhere { BookSources.id eq id }
                clearJsLibAfterCommit(BookSource::class.java, id)
                UserSourcePrefs.deleteWhere { UserSourcePrefs.sourceId eq id }
                SourceSubscriptionItems.deleteWhere { SourceSubscriptionItems.sourceId eq id }
                parsedCache.remove(id)
                changed.add(id)
            }
            items.addAll(removed.map { PublicSyncItem(it[BookSources.name], it[BookSources.url], "remove") })
            PublicSyncPreview(added, updated, removed.size, unchanged, revision, items)
        }
        changed.forEach(searchCache::invalidateSource)
        return result
    }

    /**
     * 批量操作
     * action: enable / disable / enableExplore / disableExplore / addGroup / removeGroup / setPublic / setPrivate
     */
    suspend fun batch(user: UserPrincipal, ids: List<Long>, action: String, value: String?) {
        if (action == "delete") return delete(user, ids)
        val changedIds = mutableSetOf<Long>()
        dbQuery {
            if (action == "top") {
                val rows = BookSources.selectAll()
                    .where { (BookSources.ownerId eq user.id) and (BookSources.isPublic eq false) }
                    .orderBy(BookSources.customOrder to SortOrder.ASC, BookSources.id to SortOrder.ASC).toList()
                val selected = ids.toSet()
                if (rows.any { it[BookSources.id].value in selected && !it.canEdit(user) }) {
                    throw ForbiddenException("只能修改自己的书源")
                }
                val (first, rest) = rows.partition { it[BookSources.id].value in selected }
                (first + rest).forEachIndexed { order, row ->
                    val src = row.toSource()
                    src.customOrder = order
                    writeSource(row[BookSources.id].value, src, null)
                    changedIds.add(row[BookSources.id].value)
                }
                return@dbQuery
            }
            ids.forEach { id ->
                val row = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull() ?: return@forEach
                val editable = row.canEdit(user)
                // 公共书源的启用状态对普通用户是个人设置
                if (!editable || (row[BookSources.ownerId] != user.id && action in setOf("enable", "disable"))) {
                    if (action == "enable" || action == "disable") {
                        UserSourcePrefs.upsert {
                            it[userId] = user.id
                            it[sourceId] = id
                            it[enabled] = action == "enable"
                        }
                        changedIds.add(id)
                        return@forEach
                    }
                    if (!editable) throw ForbiddenException("只能修改自己的书源")
                }
                val src = row.toSource()
                var public: Boolean? = null
                when (action) {
                    "enable" -> src.enabled = true
                    "disable" -> src.enabled = false
                    "enableExplore" -> src.enabledExplore = true
                    "disableExplore" -> src.enabledExplore = false
                    "addGroup" -> value?.let { src.addGroup(it) }
                    "removeGroup" -> value?.let { src.removeGroup(it) }
                    "setPublic", "setPrivate" -> throw BadRequestException("请使用公共书源同步")
                    "setProxy" -> src.proxyMode = checkProxyMode(value)
                    else -> throw BadRequestException("未知操作 $action")
                }
                writeSource(id, src, public)
                changedIds.add(id)
            }
        }
        changedIds.forEach(searchCache::invalidateSource)
    }

    /**
     * 在当前用户能编辑的书源里把分组 [from] 改名为 [to]；[to] 为空表示删除这个分组（书源本身保留）。
     * 别人的公共书源改不了，计入 skipped 让前端提示。
     */
    suspend fun renameGroup(user: UserPrincipal, from: String, to: String?): GroupChangeResult {
        val old = from.trim()
        val new = to?.trim().orEmpty()
        if (old.isEmpty()) throw BadRequestException("分组名不能为空")
        if (new.contains(AppPattern.splitGroupRegex)) throw BadRequestException("分组名不能包含逗号或分号")
        val visible = list(user).filter { s ->
            s.bookSourceGroup?.split(AppPattern.splitGroupRegex)?.any { it.trim() == old } == true
        }
        val (editable, readonly) = visible.partition { it.canEdit }
        dbQuery {
            editable.forEach { s ->
                val row = BookSources.selectAll().where { BookSources.id eq s.id }.firstOrNull() ?: return@forEach
                val src = row.toSource()
                src.bookSourceGroup = src.bookSourceGroup?.split(AppPattern.splitGroupRegex)
                    ?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?.map { if (it == old) new else it }?.filter { it.isNotEmpty() }
                    ?.distinct()?.joinToString(",")?.ifEmpty { null }
                writeSource(s.id, src, null)
            }
        }
        editable.forEach { searchCache.invalidateSource(it.id) }
        return GroupChangeResult(editable.size, readonly.size)
    }

    /**
     * 批量清理或合并分组：
     * - action = "remove"：从可编辑书源中一次性移除 [groups] 中的所有分组（书源保留）
     * - action = "merge"：将 [groups] 中的所有分组一次性合并替换为 [target]
     */
    suspend fun batchGroups(user: UserPrincipal, groups: List<String>, action: String, target: String?): GroupChangeResult {
        val selected = groups.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (selected.isEmpty()) throw BadRequestException("请先勾选分组")
        if (action !in setOf("remove", "merge")) throw BadRequestException("未知操作 $action")
        val mergedTarget = if (action == "merge") {
            val t = target?.trim().orEmpty()
            if (t.isEmpty()) throw BadRequestException("分组名不能为空")
            if (t.contains(AppPattern.splitGroupRegex)) throw BadRequestException("分组名不能包含逗号或分号")
            t.take(255)
        } else {
            ""
        }
        val visible = list(user).filter { s ->
            s.bookSourceGroup?.split(AppPattern.splitGroupRegex)?.any { it.trim() in selected } == true
        }
        val (editable, readonly) = visible.partition { it.canEdit }
        dbQuery {
            editable.forEach { s ->
                val row = BookSources.selectAll().where { BookSources.id eq s.id }.firstOrNull() ?: return@forEach
                val src = row.toSource()
                src.bookSourceGroup = src.bookSourceGroup?.split(AppPattern.splitGroupRegex)
                    ?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?.mapNotNull { g ->
                        if (g in selected) mergedTarget.takeIf { it.isNotEmpty() } else g
                    }
                    ?.distinct()?.joinToString(",")?.ifEmpty { null }
                writeSource(s.id, src, null)
            }
        }
        editable.forEach { searchCache.invalidateSource(it.id) }
        return GroupChangeResult(editable.size, readonly.size)
    }

    suspend fun groups(user: UserPrincipal): List<String> =
        list(user).flatMap { it.bookSourceGroup?.split(Regex("[,;，；]")) ?: emptyList() }
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    enum class ExportScope { VISIBLE, PRIVATE, PUBLIC }

    suspend fun export(user: UserPrincipal, ids: List<Long>?, scope: ExportScope = ExportScope.VISIBLE): List<BookSource> {
        return dbQuery {
            val visible = when (scope) {
                ExportScope.VISIBLE -> visibleOp(user)
                ExportScope.PRIVATE -> (BookSources.ownerId eq user.id) and (BookSources.isPublic eq false)
                ExportScope.PUBLIC -> BookSources.isPublic eq true
            }
            BookSources.selectAll().where { if (ids == null) visible else visible and (BookSources.id inList ids) }
                .orderBy(BookSources.customOrder to SortOrder.ASC)
                .map { it.toSource() }
        }
    }

    /**
     * 书源校验的结果写回书源（与 App 相同）：去掉旧的“…失效”“校验超时”分组，失败时加上新的分组，记录响应时间。
     * 只修改自己能编辑的书源，返回是否能修改（公共书源普通用户不能改）
     */
    /** 校验后记录响应时间（用于排序，不改分组）；返回当前用户能否修改 / 删除这个书源 */
    suspend fun recordCheckTime(user: UserPrincipal, id: Long, time: Long): Boolean = dbQuery {
        val row = BookSources.selectAll().where { BookSources.id eq id }.firstOrNull() ?: return@dbQuery false
        BookSources.update({ BookSources.id eq id }) { it[respondTime] = time }
        row.canEdit(user)
    }

    /** 更新书源响应时间（用于排序） */
    suspend fun updateRespondTime(id: Long, time: Long) {
        dbQuery {
            BookSources.update({ BookSources.id eq id }) { it[respondTime] = time }
        }
    }
}
