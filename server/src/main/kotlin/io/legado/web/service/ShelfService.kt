package io.legado.web.service

import io.legado.web.security.ScriptUrls
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.webBook.BookContent
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.ForbiddenException
import io.legado.web.auth.NotFoundException
import io.legado.web.auth.UserPrincipal
import io.legado.web.config.AppSettings
import io.legado.web.db.BookGroups
import io.legado.web.db.Bookmarks
import io.legado.web.db.Books
import io.legado.web.db.ChapterContents
import io.legado.web.db.Chapters
import io.legado.web.db.dbQuery
import io.legado.web.engine.runEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

data class BookDto(
    val id: Long,
    val bookUrl: String,
    val tocUrl: String,
    val origin: String,
    val originName: String,
    val name: String,
    val author: String,
    val kind: String?,
    val coverUrl: String?,
    val intro: String?,
    val type: Int,
    val groupId: Long,
    val inShelf: Boolean,
    val latestChapterTitle: String?,
    val latestChapterTime: Long,
    val lastCheckTime: Long,
    val lastCheckCount: Int,
    val totalChapterNum: Int,
    val durChapterTitle: String?,
    val durChapterIndex: Int,
    val durChapterPos: Int,
    val durChapterTime: Long,
    val wordCount: String?,
    val canUpdate: Boolean,
    val order: Int,
    val customCoverUrl: String?,
    val customIntro: String?,
    /** 书源是否仍然可用 */
    var sourceId: Long? = null,
    /** 书源是否提供段评（ruleReview） */
    var hasReview: Boolean = false,
    /** 书源是否启用事件回调（eventListener + callBackJs） */
    var hasEventListener: Boolean = false,
    /** 书源是否启用自定义按钮（customButton + eventListener + callBackJs） */
    var hasCustomButton: Boolean = false,
    /** 本地书籍（用户上传的 EPUB / TXT） */
    val isLocal: Boolean = false,
    /** 音频书籍（来自音频书源，正文是音频地址） */
    val isAudio: Boolean = false,
    /** 视频（短剧等，来自视频书源，正文是视频地址） */
    val isVideo: Boolean = false,
    /** 图片（漫画，来自图片书源，正文是图片） */
    val isImage: Boolean = false,
    /** 正文处理（按书保存，与 App 的 readConfig 相同）：重新分段、删除重复标题、替换净化 */
    val reSegment: Boolean = false,
    val removeSameTitle: Boolean = true,
    val useReplaceRule: Boolean = true,
)

data class ChapterDto(
    val index: Int,
    val title: String,
    val isVolume: Boolean,
    val isVip: Boolean,
    val isPay: Boolean,
    val tag: String?,
    val cached: Boolean,
)

/** 书内搜索结果中关键字前后各保留的字数 */
private const val SNIPPET = 24

/** 书内搜索的一条结果 */
data class BookSearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    /** 关键字前后的一小段文字 */
    val snippet: String,
    /** 关键字在 snippet 中的位置 */
    val matchStart: Int,
    val matchLength: Int,
    /** 章内位置（比例，0..10000） */
    val pos: Int,
)

data class BookSearchResult(
    /** 章节总数（不含卷名） */
    val total: Int,
    /** 实际搜索的章节数（在线书籍只搜已缓存的章节） */
    val searched: Int,
    val hits: List<BookSearchHit>,
    /** 结果太多，只返回了前面一部分 */
    val truncated: Boolean,
)

data class ContentDto(
    val index: Int,
    val title: String,
    val content: String,
    val isVolume: Boolean,
    val cached: Boolean,
    /** 正文实际上是视频地址（如聚合书源的“短剧”），前端改用视频播放页 */
    val video: Boolean = false,
    /** 分页正文的后续页面获取失败，内容不完整（末尾带有提示，未缓存） */
    val incomplete: Boolean = false,
    /** 正文实际上是音频地址（混合型书源的音频章节），前端改用音频播放页 */
    val audio: Boolean = false,
    /** 正文以漫画图片为主（混合型书源的漫画章节），前端按漫画方式展示 */
    val image: Boolean = false,
)

private val chapterImgTagRegex = Regex("""<img\b[^>]*\bsrc\s*=\s*["']?[^"'\s>]+[^>]*>""", RegexOption.IGNORE_CASE)
private val chapterHtmlTagRegex = Regex("""<[^>]+>""")
private val chapterBlankRegex = Regex("""[\s\u3000]+""")
private val chapterCjkProseRegex = Regex("""[\u4e00-\u9fa5]{8,}""")

/**
 * 校验单行是否为可播放地址（支持末尾附加 Legado `,{"headers":{...}}` 参数，允许参数 JSON 内包含空格）。
 */
internal fun stripUrlOptions(url: String): String {
    val matcher = io.legado.app.model.analyzeRule.AnalyzeUrl.paramPattern.matcher(url)
    return if (matcher.find()) url.substring(0, matcher.start()).trim() else url.trim()
}

internal fun isPlayableUrlLine(line: String): Boolean {
    if (line.isEmpty() || line.any { it == '\r' || it == '\n' }) return false
    val matcher = io.legado.app.model.analyzeRule.AnalyzeUrl.paramPattern.matcher(line)
    val base = if (matcher.find()) {
        val optionsJson = line.substring(matcher.end()).trim()
        if (optionsJson.isEmpty() || io.legado.app.model.analyzeRule.AnalyzeUrl.decodeOptions(optionsJson) == null) return false
        line.substring(0, matcher.start()).trimEnd()
    } else {
        line
    }
    if (base.isEmpty() || base.any { it.isWhitespace() || it == '<' }) return false
    if (isInlinePlaylist(base)) return true
    return base.startsWith("http://", true) || base.startsWith("https://", true)
}

/**
 * 文本书源返回的正文实际上是视频地址时（聚合书源的短剧、影视等，App 中多靠书源自己打开网页播放器），取出该地址。
 * 判断：正文很短，只有一个网址，且网址是视频文件 / m3u8，或正文带有“播放直链”等提示
 */
fun detectVideoUrl(content: String): String? {
    val inline = content.trim()
    if (inline.length <= 5_592_600 && isInlinePlaylist(inline) && isPlayableUrlLine(inline)) return inline
    if (content.length > 3000) return null
    val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty() || lines.size > 8) return null
    val urls = lines.filter { isPlayableUrlLine(it) && !isInlinePlaylist(it) }
    if (urls.size != 1) return null
    val url = urls[0]
    val cleanUrl = stripUrlOptions(url)
    val path = cleanUrl.substringBefore('#').substringBefore('?').lowercase()
    val isVideoFile = Regex("""\.(m3u8|mpd|mp4|flv|webm|mov|mkv|m4v|ts)$""").containsMatchIn(path) ||
        Regex("""/(m3u8|hls|mpd)(?:/|$)""").containsMatchIn(path) ||
        cleanUrl.contains(".m3u8", true) ||
        cleanUrl.contains(".mpd", true)
    val hinted = Regex("播放直链|视频直链|开启播放|播放地址").containsMatchIn(content)
    return url.takeIf { isVideoFile || hinted }
}

/** 混合型书源单章返回音频直链时取出该地址。 */
fun detectAudioUrl(content: String): String? {
    if (content.length > 3000) return null
    val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty() || lines.size > 8) return null
    val urls = lines.filter { isPlayableUrlLine(it) && !isInlinePlaylist(it) }
    if (urls.size != 1) return null
    val url = urls[0]
    val path = stripUrlOptions(url).substringBefore('#').substringBefore('?').lowercase()
    val isAudioFile = Regex("""\.(mp3|m4a|aac|ogg|oga|opus|wav|flac|amr|wma)$""").containsMatchIn(path)
    val hinted = Regex("音频直链|听书直链|音频地址").containsMatchIn(content)
    return url.takeIf { isAudioFile || hinted }
}

/** 混合型书源单章以漫画图片为主（非插图长文）时识别为漫画章节。 */
fun detectImageChapter(content: String): Boolean {
    if (!chapterImgTagRegex.containsMatchIn(content)) return false
    val plain = content.replace(chapterImgTagRegex, "").replace(chapterHtmlTagRegex, "").replace(chapterBlankRegex, "")
    return plain.length <= 40
}

/** 识别混合型书源里确实为普通文本正文的内容，避免把单行损坏地址误判成文本章。 */
internal fun detectTextChapter(content: String): Boolean {
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return false
    return trimmed.length > 80 ||
        trimmed.lineSequence().count { it.isNotBlank() } >= 2 ||
        chapterCjkProseRegex.containsMatchIn(trimmed)
}

internal fun isCacheableChapterContent(bookType: Int, content: String): Boolean {
    if (content.isBlank() || BookContent.isIncomplete(content)) return false
    if ((bookType and (BookType.audio or BookType.video)) != 0) {
        return isPlayableTarget(extractMediaUrl(content))
    }
    return true
}

/** 按书类型与本章实际内容判定阅读器形态，不把单章形态写死到整本书。 */
internal fun detectChapterMediaMode(bookType: Int, content: String): String {
    if (bookType and BookType.video != 0) return "video"
    if (bookType and BookType.audio != 0) return "audio"
    if (detectVideoUrl(content) != null) return "video"
    if (bookType and BookType.image != 0) return "image"
    if (detectAudioUrl(content) != null) return "audio"
    if (detectImageChapter(content)) return "image"
    return "text"
}

data class GroupDto(val id: Long, val name: String, val order: Int)

/** 加入书架 / 打开书籍的请求 */
data class OpenBookRequest(
    val bookUrl: String = "",
    val origin: String = "",
    val sourceId: Long? = null,
    val name: String = "",
    val author: String = "",
    val kind: String? = null,
    val coverUrl: String? = null,
    val intro: String? = null,
    val wordCount: String? = null,
    val latestChapterTitle: String? = null,
    val tocUrl: String? = null,
    val type: Int? = null,
    val variable: String? = null,
    val inShelf: Boolean = false,
    val groupId: Long? = null,
)

class ShelfService(
    private val sourceService: SourceService,
    private val replaceService: ReplaceRuleService,
    private val settings: AppSettings,
) {
    /** 本地书籍（EPUB / TXT），由 Application 设置 */
    lateinit var localBooks: LocalBookService

    /** 阅读进度保存成功后调用（WebDAV 进度同步），由 Application 设置 */
    var onProgressSaved: ((UserPrincipal, Long) -> Unit)? = null
    var progressEvents = ProgressEvents()

    private val bookLocks = ConcurrentHashMap<Long, Mutex>()
    private fun lock(bookId: Long) = bookLocks.getOrPut(bookId) { Mutex() }
    private val openLocks = Array(64) { Mutex() }

    private fun ResultRow.toDto() = BookDto(
        id = this[Books.id].value,
        bookUrl = this[Books.bookUrl],
        tocUrl = this[Books.tocUrl],
        origin = this[Books.origin],
        originName = this[Books.originName],
        name = this[Books.name],
        author = this[Books.author],
        kind = this[Books.kind],
        coverUrl = this[Books.coverUrl],
        intro = this[Books.intro],
        type = this[Books.type],
        groupId = this[Books.groupId],
        inShelf = this[Books.inShelf],
        latestChapterTitle = this[Books.latestChapterTitle],
        latestChapterTime = this[Books.latestChapterTime],
        lastCheckTime = this[Books.lastCheckTime],
        lastCheckCount = this[Books.lastCheckCount],
        totalChapterNum = this[Books.totalChapterNum],
        durChapterTitle = this[Books.durChapterTitle],
        durChapterIndex = this[Books.durChapterIndex],
        durChapterPos = this[Books.durChapterPos],
        durChapterTime = this[Books.durChapterTime],
        wordCount = this[Books.wordCount],
        canUpdate = this[Books.canUpdate],
        order = this[Books.order],
        customCoverUrl = this[Books.customCoverUrl],
        customIntro = this[Books.customIntro],
        isLocal = LocalBookService.isLocal(this[Books.origin]),
        isAudio = this[Books.type] and io.legado.app.constant.BookType.audio != 0,
        isVideo = this[Books.type] and io.legado.app.constant.BookType.video != 0,
        isImage = this[Books.type] and io.legado.app.constant.BookType.image != 0,
    ).let { dto ->
        val rc = readConfigOf(this)
        // 替换净化没设置时：漫画关闭、其他开启（与 ReplaceRuleService.useReplaceRule 相同）
        val replace = rc?.useReplaceRule ?: !dto.isImage
        if (rc == null) dto.copy(useReplaceRule = replace)
        else dto.copy(reSegment = rc.reSegment, removeSameTitle = rc.removeSameTitle, useReplaceRule = replace)
    }

    private fun readConfigOf(row: ResultRow): Book.ReadConfig? =
        row[Books.readConfig]?.let { GSON.fromJsonObject<Book.ReadConfig>(it).getOrNull() }

    private fun ResultRow.toEngineBook() = Book(
        bookUrl = this[Books.bookUrl],
        tocUrl = this[Books.tocUrl],
        origin = this[Books.origin],
        originName = this[Books.originName],
        name = this[Books.name],
        author = this[Books.author],
        kind = this[Books.kind],
        coverUrl = this[Books.coverUrl],
        intro = this[Books.intro],
        type = this[Books.type],
        latestChapterTitle = this[Books.latestChapterTitle],
        latestChapterTime = this[Books.latestChapterTime],
        lastCheckTime = this[Books.lastCheckTime],
        lastCheckCount = this[Books.lastCheckCount],
        totalChapterNum = this[Books.totalChapterNum],
        durChapterTitle = this[Books.durChapterTitle],
        durChapterIndex = this[Books.durChapterIndex],
        durChapterPos = this[Books.durChapterPos],
        wordCount = this[Books.wordCount],
        variable = this[Books.variable],
        readConfig = readConfigOf(this),
    )

    private fun ResultRow.toChapter(bookUrl: String) = BookChapter(
        url = this[Chapters.url],
        title = this[Chapters.title],
        isVolume = this[Chapters.isVolume],
        baseUrl = this[Chapters.baseUrl],
        bookUrl = bookUrl,
        index = this[Chapters.index],
        isVip = this[Chapters.isVip],
        isPay = this[Chapters.isPay],
        tag = this[Chapters.tag],
        wordCount = this[Chapters.wordCount],
        variable = this[Chapters.variable],
    )

    private suspend fun bookRow(user: UserPrincipal, bookId: Long): ResultRow = dbQuery {
        Books.selectAll().where { (Books.id eq bookId) and (Books.userId eq user.id) }.firstOrNull()
    } ?: throw NotFoundException("书籍不存在")

    // ---------------- 书架 ----------------

    suspend fun shelf(user: UserPrincipal): List<BookDto> = dbQuery {
        Books.selectAll().where { (Books.userId eq user.id) and (Books.inShelf eq true) }
            .orderBy(Books.durChapterTime, SortOrder.DESC)
            .map { it.toDto() }
    }

    suspend fun getBook(user: UserPrincipal, bookId: Long): BookDto {
        val dto = bookRow(user, bookId).toDto()
        val stored = sourceService.findByUrl(user, dto.origin)
        dto.sourceId = stored?.id
        dto.hasReview = ReviewService.hasReview(stored?.source)
        val hasCallback = stored?.source?.let { it.eventListener && !it.ruleContent?.callBackJs.isNullOrBlank() } == true
        dto.hasEventListener = hasCallback
        dto.hasCustomButton = hasCallback && stored.source.customButton
        return dto
    }

    /**
     * 打开一本书：已存在则直接返回，否则获取详情和目录后保存
     */
    suspend fun open(user: UserPrincipal, req: OpenBookRequest): BookDto {
        if (req.bookUrl.isBlank()) throw BadRequestException("bookUrl 不能为空")
        sourceService.requireTrustedUrls(user, req.bookUrl, req.tocUrl, req.coverUrl)
        val slot = (user.id.hashCode() * 31 + req.bookUrl.hashCode()).ushr(1) % openLocks.size
        return openLocks[slot].withLock { openLocked(user, req) }
    }

    private suspend fun openLocked(user: UserPrincipal, req: OpenBookRequest): BookDto {
        val existing = dbQuery {
            Books.selectAll().where { (Books.userId eq user.id) and (Books.bookUrl eq req.bookUrl) }.firstOrNull()
        }
        if (existing != null) {
            val id = existing[Books.id].value
            if (req.inShelf && !existing[Books.inShelf]) {
                dbQuery {
                    Books.update({ Books.id eq id }) {
                        it[inShelf] = true
                        req.groupId?.let { g -> it[groupId] = g }
                    }
                }
            }
            if (existing[Books.totalChapterNum] == 0) {
                runCatching { refreshToc(user, id) }
            }
            return getBook(user, id)
        }
        val stored = (req.sourceId?.let { runCatching { sourceService.get(user, it) }.getOrNull() }
            ?: sourceService.findByUrl(user, req.origin))
            ?: throw NotFoundException("书源不存在或已被删除")
        val source = stored.source
        val book = Book(
            bookUrl = req.bookUrl,
            origin = source.bookSourceUrl,
            originName = source.bookSourceName,
            name = req.name,
            author = req.author,
            kind = req.kind,
            coverUrl = req.coverUrl,
            intro = req.intro,
            wordCount = req.wordCount,
            latestChapterTitle = req.latestChapterTitle,
            tocUrl = req.tocUrl ?: "",
            type = req.type ?: 8,
            variable = req.variable,
        )
        val chapters = runEngine(user.id, 180_000) {
            WebBook.getBookInfoAwait(source, book)
            WebBook.getChapterListAwait(source, book).getOrThrow()
        }
        book.lastCheckCount = 0
        val now = System.currentTimeMillis()
        val id = runCatching {
            dbQuery {
                Books.selectAll().where { (Books.userId eq user.id) and (Books.bookUrl eq req.bookUrl) }.firstOrNull()?.let { row ->
                    val foundId = row[Books.id].value
                    if (req.inShelf) Books.update({ Books.id eq foundId }) { it[inShelf] = true }
                    return@dbQuery foundId
                }
                val id = Books.insertAndGetId {
                    it[userId] = user.id
                    it[createdAt] = now
                    it[inShelf] = req.inShelf
                    it[groupId] = req.groupId ?: 0
                    it[durChapterTime] = now
                    writeBook(it, book)
                }.value
                saveChapters(id, chapters)
                id
            }
        }.getOrElse { e ->
            // 并发打开同一本书时另一个请求已经插入（唯一索引 user_id + book_url），使用那条记录
            dbQuery {
                Books.select(Books.id).where { (Books.userId eq user.id) and (Books.bookUrl eq req.bookUrl) }
                    .firstOrNull()?.get(Books.id)?.value
            } ?: throw e
        }
        return getBook(user, id)
    }

    /** 本地书籍的 bookUrl（不是本地书籍时报错） */
    suspend fun localBookUrl(user: UserPrincipal, bookId: Long): String {
        val row = bookRow(user, bookId)
        if (!LocalBookService.isLocal(row[Books.origin])) throw NotFoundException("不是本地书籍")
        return row[Books.bookUrl]
    }

    /** 本地书籍保存了封面文件后，书籍的封面指向封面接口（PDF 的封面由浏览器渲染第一页后上传） */
    suspend fun setLocalCover(user: UserPrincipal, bookId: Long): BookDto {
        bookRow(user, bookId)
        dbQuery { Books.update({ (Books.id eq bookId) and (Books.userId eq user.id) }) { it[coverUrl] = localBooks.coverUrl(bookId) + "?v=" + System.currentTimeMillis() } }
        return getBook(user, bookId)
    }

    /** 保存上传的本地书籍（章节由 LocalBookService 解析） */
    suspend fun addLocalBook(user: UserPrincipal, book: Book, chapters: List<BookChapter>, groupId: Long, coverPath: String?): BookDto {
        val now = System.currentTimeMillis()
        book.totalChapterNum = chapters.size
        book.latestChapterTitle = chapters.lastOrNull()?.title?.trim()
        book.latestChapterTime = now
        book.lastCheckTime = now
        val id = dbQuery {
            val id = Books.insertAndGetId {
                it[userId] = user.id
                it[createdAt] = now
                it[inShelf] = true
                it[Books.groupId] = groupId
                it[durChapterTime] = now
                writeBook(it, book)
            }.value
            saveChapters(id, chapters)
            if (coverPath != null) Books.update({ Books.id eq id }) { it[coverUrl] = localBooks.coverUrl(id) }
            id
        }
        return getBook(user, id)
    }

    private fun writeBook(it: org.jetbrains.exposed.v1.core.statements.UpdateBuilder<*>, book: Book, progress: Boolean = true) {
        it[Books.bookUrl] = book.bookUrl
        it[Books.tocUrl] = book.tocUrl
        it[Books.origin] = book.origin
        it[Books.originName] = book.originName
        it[Books.name] = book.name.ifBlank { "未知书名" }.take(255)
        it[Books.author] = book.author.take(255)
        it[Books.kind] = book.kind
        it[Books.coverUrl] = book.coverUrl
        it[Books.intro] = book.intro
        it[Books.type] = book.type
        it[Books.latestChapterTitle] = book.latestChapterTitle
        it[Books.latestChapterTime] = book.latestChapterTime
        it[Books.lastCheckTime] = book.lastCheckTime
        it[Books.lastCheckCount] = book.lastCheckCount
        it[Books.totalChapterNum] = book.totalChapterNum
        if (progress) it[Books.durChapterTitle] = book.durChapterTitle
        it[Books.wordCount] = book.wordCount?.take(64)
        it[Books.variable] = book.variable
    }

    private fun saveChapters(bookId: Long, chapters: List<BookChapter>) {
        Chapters.deleteWhere { Chapters.bookId eq bookId }
        Chapters.batchInsert(chapters, shouldReturnGeneratedValues = false) { c ->
            this[Chapters.bookId] = bookId
            this[Chapters.index] = c.index
            this[Chapters.url] = c.url
            this[Chapters.title] = c.title
            this[Chapters.isVolume] = c.isVolume
            this[Chapters.baseUrl] = c.baseUrl
            this[Chapters.tag] = c.tag
            this[Chapters.isVip] = c.isVip
            this[Chapters.isPay] = c.isPay
            this[Chapters.wordCount] = c.wordCount?.take(64)
            this[Chapters.variable] = c.variable
        }
        // 章节地址变化后缓存的正文可能错位，按 url 校验，不匹配的删除
        val valid = chapters.associate { it.index to it.url }
        ChapterContents.selectAll().where { ChapterContents.bookId eq bookId }
            .map { it[ChapterContents.index] to it[ChapterContents.chapterUrl] }
            .filter { (i, url) -> valid[i] != url }
            .forEach { (i, _) ->
                ChapterContents.deleteWhere { (ChapterContents.bookId eq bookId) and (ChapterContents.index eq i) }
            }
    }

    /**
     * 刷新详情 + 目录
     */
    suspend fun refreshToc(user: UserPrincipal, bookId: Long, refreshInfo: Boolean = false, txtTocUrl: String? = null): BookDto {
        // “js 处理”会在服务器上执行：没有权限时只能使用已有目录规则里的脚本
        val tocJs = txtTocUrl?.split(io.legado.app.model.localBook.TextFile.spaceChars, limit = 2)?.getOrNull(1)
        if (!tocJs.isNullOrBlank() && !localBooks.tocRules.canEdit(user) &&
            localBooks.tocRules.list(user.id).none { it.replacement == tocJs }
        ) throw ForbiddenException("“js 处理”会在服务器上执行，需要“添加书源”的权限")
        lock(bookId).withLock {
            val row = bookRow(user, bookId)
            val book = row.toEngineBook()
            if (LocalBookService.isLocal(book.origin)) {
                // PDF 的目录按页数生成：页数取自当前目录最后一章
                val pdfPages = if (book.bookUrl.endsWith(".pdf")) dbQuery {
                    Chapters.select(Chapters.url).where { Chapters.bookId eq bookId }
                        .orderBy(Chapters.index, SortOrder.DESC).limit(1).firstOrNull()?.get(Chapters.url)
                }?.let { io.legado.web.local.PdfParser.pagesOf(it) } else null
                val parsed = localBooks.reparse(user.id, book, txtTocUrl, pdfPages)
                val chapters = parsed.chapters
                dbQuery {
                    Books.update({ Books.id eq bookId }) {
                        it[totalChapterNum] = chapters.size
                        it[latestChapterTitle] = chapters.lastOrNull()?.title?.trim()
                        it[lastCheckTime] = System.currentTimeMillis()
                        parsed.tocUrl?.let { u -> it[tocUrl] = u }
                        parsed.wordCount?.let { w -> it[wordCount] = w.take(64) }
                    }
                    saveChapters(bookId, chapters)
                }
                return getBook(user, bookId)
            }
            val stored = sourceService.findByUrl(user, book.origin)
                ?: throw NotFoundException("书源「${book.originName}」不存在，请换源")
            val oldTotal = book.totalChapterNum
            val chapters = runEngine(user.id, 180_000) {
                if (refreshInfo || book.tocUrl.isBlank()) {
                    WebBook.getBookInfoAwait(stored.source, book, canReName = false)
                }
                WebBook.getChapterListAwait(stored.source, book, runPerJs = true).getOrThrow()
            }
            if (book.totalChapterNum > oldTotal && oldTotal > 0) {
                book.lastCheckCount = book.totalChapterNum - oldTotal
            }
            dbQuery {
                Books.update({ Books.id eq bookId }) {
                    writeBook(it, book, progress = false)
                }
                saveChapters(bookId, chapters)
            }
        }
        return getBook(user, bookId)
    }

    suspend fun chapters(user: UserPrincipal, bookId: Long): List<ChapterDto> {
        bookRow(user, bookId)
        // 还没有目录（例如从 App 备份导入的书）：先从书源获取
        val hasChapters = dbQuery { Chapters.select(Chapters.index).where { Chapters.bookId eq bookId }.limit(1).any() }
        if (!hasChapters) runCatching { refreshToc(user, bookId) }
        return dbQuery {
            val cached = ChapterContents.select(ChapterContents.index)
                .where { ChapterContents.bookId eq bookId }
                .map { it[ChapterContents.index] }.toSet()
            Chapters.selectAll().where { Chapters.bookId eq bookId }
                .orderBy(Chapters.index, SortOrder.ASC)
                .map {
                    ChapterDto(
                        index = it[Chapters.index],
                        title = it[Chapters.title],
                        isVolume = it[Chapters.isVolume],
                        isVip = it[Chapters.isVip],
                        isPay = it[Chapters.isPay],
                        tag = it[Chapters.tag],
                        cached = it[Chapters.index] in cached,
                    )
                }
        }
    }

    /**
     * 获取章节正文（优先缓存）
     */
    suspend fun content(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): ContentDto =
        loadContent(user, bookId, index, refresh).also { ScriptUrls.rememberContentImages(user.id, it.content) }

    private suspend fun loadContent(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): ContentDto {
        val row = bookRow(user, bookId)
        val book = row.toEngineBook()
        val chapterRow = dbQuery {
            Chapters.selectAll().where { (Chapters.bookId eq bookId) and (Chapters.index eq index) }.firstOrNull()
        } ?: throw NotFoundException("章节不存在")
        val chapter = chapterRow.toChapter(book.bookUrl)
        if (LocalBookService.isLocal(book.origin)) {
            val urls = if (LocalBookService.needsAllUrls(chapter.url)) dbQuery {
                Chapters.select(Chapters.url).where { Chapters.bookId eq bookId }.orderBy(Chapters.index, SortOrder.ASC).map { it[Chapters.url] }
            } else emptyList()
            val raw = localBooks.content(user.id, bookId, book.bookUrl, chapter.url, urls, index, chapter.title)
            return ContentDto(index, chapter.getDisplayTitle(), replaceService.apply(user, book, chapter.title, raw), chapter.isVolume, true)
        }
        if (!refresh) {
            val cached = dbQuery {
                ChapterContents.selectAll()
                    .where { (ChapterContents.bookId eq bookId) and (ChapterContents.index eq index) }
                    .firstOrNull()
            }
            if (cached != null && cached[ChapterContents.chapterUrl] == chapter.url) {
                val text = cached[ChapterContents.content]
                val mode = detectChapterMediaMode(row[Books.type], text)
                val body = if (mode == "video" || mode == "audio") text else replaceService.apply(user, book, chapter.title, text)
                return ContentDto(
                    index, chapter.getDisplayTitle(),
                    body,
                    chapter.isVolume, true,
                    video = mode == "video",
                    audio = mode == "audio",
                    image = mode == "image",
                )
            }
        }
        val raw = fetchContent(user, bookId, book, chapter)
        val mode = detectChapterMediaMode(row[Books.type], raw)
        val body = if (mode == "video" || mode == "audio") raw else replaceService.apply(user, book, chapter.title, raw)
        return ContentDto(
            index, chapter.getDisplayTitle(), body,
            chapter.isVolume, false,
            video = mode == "video",
            incomplete = BookContent.isIncomplete(raw),
            audio = mode == "audio",
            image = mode == "image",
        )
    }

    /**
     * 章节的原始正文（不应用替换规则），音频书籍的正文就是音频地址。
     * [refresh] 为 true 时重新从书源获取（音频地址常带有效期，过期后需要刷新）。
     */
    /**
     * 书内全文搜索：本地书籍搜索全书，在线书籍只搜已缓存的章节（未缓存的章节需要向书源逐章请求，容易被限流，不在这里抓取）。
     * 搜索的是应用替换规则后的正文，与阅读时看到的一致；不区分大小写
     */
    suspend fun searchBook(user: UserPrincipal, bookId: Long, keyword: String, limit: Int = 300): BookSearchResult {
        val q = keyword.trim()
        if (q.isEmpty()) throw BadRequestException("请输入要搜索的内容")
        if (q.length > 100) throw BadRequestException("搜索内容过长")
        val book = bookRow(user, bookId).toEngineBook()
        val chapters = dbQuery {
            Chapters.selectAll().where { Chapters.bookId eq bookId }.orderBy(Chapters.index, SortOrder.ASC)
                .map { it.toChapter(book.bookUrl) }
        }.filter { !it.isVolume }
        val local = LocalBookService.isLocal(book.origin)
        val urls = if (local && chapters.any { LocalBookService.needsAllUrls(it.url) }) dbQuery {
            Chapters.select(Chapters.url).where { Chapters.bookId eq bookId }.orderBy(Chapters.index, SortOrder.ASC).map { it[Chapters.url] }
        } else emptyList()
        // 在线书籍：已缓存的正文（章节地址变了的缓存已过时，不算）
        val cached: Map<Int, String> = if (local) emptyMap() else dbQuery {
            val urlOf = chapters.associate { it.index to it.url }
            ChapterContents.selectAll().where { ChapterContents.bookId eq bookId }
                .filter { urlOf[it[ChapterContents.index]] == it[ChapterContents.chapterUrl] }
                .associate { it[ChapterContents.index] to it[ChapterContents.content] }
        }
        val tag = Regex("<[^>]*>")
        val space = Regex("\\s+")
        val hits = mutableListOf<BookSearchHit>()
        var searched = 0
        var truncated = false
        outer@ for (ch in chapters) {
            val raw = if (local) {
                runCatching { localBooks.content(user.id, bookId, book.bookUrl, ch.url, urls, ch.index, ch.title) }.getOrNull()
            } else cached[ch.index]
            raw ?: continue
            searched++
            val text = replaceService.apply(user, book, ch.title, raw).replace(tag, "")
            var i = text.indexOf(q, ignoreCase = true)
            while (i >= 0) {
                if (hits.size >= limit) {
                    truncated = true
                    break@outer
                }
                val from = maxOf(0, i - SNIPPET)
                val before = text.substring(from, i).replace(space, " ")
                val after = text.substring(i + q.length, minOf(text.length, i + q.length + SNIPPET)).replace(space, " ")
                hits.add(
                    BookSearchHit(
                        chapterIndex = ch.index,
                        chapterTitle = ch.getDisplayTitle(),
                        snippet = (if (from > 0) "…" else "") + before.trimStart() + text.substring(i, i + q.length) + after.trimEnd(),
                        matchStart = (if (from > 0) 1 else 0) + before.trimStart().length,
                        matchLength = q.length,
                        pos = (i.toLong() * 10000 / maxOf(1, text.length)).toInt(),
                    )
                )
                i = text.indexOf(q, i + q.length, ignoreCase = true)
            }
        }
        return BookSearchResult(total = chapters.size, searched = searched, hits = hits, truncated = truncated)
    }

    /** 在线书籍已缓存的有效章节数（章节地址变了的缓存不算），bookId -> 数量 */
    suspend fun cachedChapterCounts(user: UserPrincipal, bookIds: Collection<Long>): Map<Long, Int> {
        if (bookIds.isEmpty()) return emptyMap()
        return dbQuery {
            val count = ChapterContents.index.count()
            bookIds.distinct().chunked(500).flatMap { ids ->
                Books.join(Chapters, JoinType.LEFT, Books.id, Chapters.bookId)
                    .join(ChapterContents, JoinType.LEFT, Chapters.bookId, ChapterContents.bookId) {
                        (Chapters.index eq ChapterContents.index) and (Chapters.url eq ChapterContents.chapterUrl)
                    }
                    .select(Books.id, count)
                    .where { (Books.userId eq user.id) and (Books.id inList ids) }
                    .groupBy(Books.id)
                    .map { it[Books.id].value to it[count].toInt() }
            }.toMap()
        }
    }

    /**
     * 把在线书籍已缓存的章节按目录顺序拼成 TXT 写入 [out]，未缓存的章节只写标题和占位说明，不联网获取。
     * 正文套用用户的替换规则，去掉 HTML 标签。逐章读取，避免整本书一次载入内存
     */
    suspend fun exportCachedTxt(user: UserPrincipal, bookId: Long, out: java.io.Writer) {
        val row = bookRow(user, bookId)
        if (LocalBookService.isLocal(row[Books.origin])) throw BadRequestException("本地书籍请直接下载原文件")
        val book = row.toEngineBook()
        val chapters = dbQuery {
            Chapters.selectAll().where { Chapters.bookId eq bookId }.orderBy(Chapters.index, SortOrder.ASC)
                .map { it.toChapter(book.bookUrl) }
        }
        val tag = Regex("<[^>]*>")
        out.write(book.name)
        out.write("\n")
        if (book.author.isNotBlank()) out.write("作者：${book.author}\n")
        out.write("\n")
        for (ch in chapters) {
            out.write(ch.getDisplayTitle())
            out.write("\n\n")
            if (ch.isVolume) continue
            val raw = dbQuery {
                ChapterContents.select(ChapterContents.content, ChapterContents.chapterUrl)
                    .where { (ChapterContents.bookId eq bookId) and (ChapterContents.index eq ch.index) }
                    .firstOrNull()?.takeIf { it[ChapterContents.chapterUrl] == ch.url }?.get(ChapterContents.content)
            }
            if (raw == null) {
                out.write("（本章未缓存，请在 legado-web 中缓存后重新下载）\n\n")
                continue
            }
            out.write(replaceService.apply(user, book, ch.title, raw).replace(tag, "").trim())
            out.write("\n\n")
        }
    }

    internal suspend fun chapterSubContent(user: UserPrincipal, bookId: Long, index: Int): Pair<String?, String?> {
        bookRow(user, bookId)
        val rawVar = dbQuery {
            Chapters.select(Chapters.variable)
                .where { (Chapters.bookId eq bookId) and (Chapters.index eq index) }
                .firstOrNull()?.get(Chapters.variable)
        } ?: return null to null
        val map = GSON.fromJsonObject<Map<String, Any?>>(rawVar).getOrNull() ?: return null to null
        val lyric = map["lyric"]?.toString()?.takeIf { it.isNotBlank() }?.take(2 * 1024 * 1024)
        val danmaku = map["danmaku"]?.toString()?.takeIf { it.isNotBlank() }?.take(2 * 1024 * 1024)
        return lyric to danmaku
    }

    internal data class RawChapterContent(
        val bookType: Int,
        val content: String,
        val fromCache: Boolean,
    )

    internal suspend fun rawChapterContent(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): RawChapterContent {
        val row = bookRow(user, bookId)
        val book = row.toEngineBook()
        val chapter = dbQuery {
            Chapters.selectAll().where { (Chapters.bookId eq bookId) and (Chapters.index eq index) }.firstOrNull()
        }?.toChapter(book.bookUrl) ?: throw NotFoundException("章节不存在")
        if (!refresh) {
            val cached = dbQuery {
                ChapterContents.selectAll()
                    .where { (ChapterContents.bookId eq bookId) and (ChapterContents.index eq index) }
                    .firstOrNull()
            }
            if (cached != null && cached[ChapterContents.chapterUrl] == chapter.url) {
                return RawChapterContent(row[Books.type], cached[ChapterContents.content], fromCache = true)
            }
        }
        return RawChapterContent(row[Books.type], fetchContent(user, bookId, book, chapter), fromCache = false)
    }

    internal suspend fun rawContentWithType(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): Pair<Int, String> =
        rawChapterContent(user, bookId, index, refresh).let { it.bookType to it.content }

    suspend fun rawContent(user: UserPrincipal, bookId: Long, index: Int, refresh: Boolean): String =
        rawContentWithType(user, bookId, index, refresh).second

    /**
     * 正文图片点击（段评气泡、本章说卡片等）的执行上下文。
     * 只接受本章正文中确实存在的图片地址，点击脚本取自图片地址里的参数，不接受前端提交的任意脚本。
     */
    suspend fun imageClickContext(user: UserPrincipal, bookId: Long, index: Int, src: String): Triple<BookSource, Book, BookChapter> {
        if (src.isBlank()) throw BadRequestException("图片地址为空")
        val content = content(user, bookId, index, false)
        if (!content.content.contains(src)) throw BadRequestException("图片不在本章正文中，请刷新本章后重试")
        return chapterContext(user, bookId, index)
    }

    /** 书源、书籍、章节（在引擎中执行与章节相关的书源规则时使用，如段评） */
    suspend fun chapterContext(user: UserPrincipal, bookId: Long, index: Int): Triple<BookSource, Book, BookChapter> {
        val book = bookRow(user, bookId).toEngineBook()
        val chapter = dbQuery {
            Chapters.selectAll().where { (Chapters.bookId eq bookId) and (Chapters.index eq index) }.firstOrNull()
        }?.toChapter(book.bookUrl) ?: throw NotFoundException("章节不存在")
        val source = sourceService.findByUrl(user, book.origin)?.source
            ?: throw NotFoundException("书源「${book.originName}」不存在")
        return Triple(source, book, chapter)
    }

    /** 书源事件回调上下文（章节可为空，如详情页操作） */
    suspend fun callbackContext(user: UserPrincipal, bookId: Long, index: Int?): Triple<BookSource, Book, BookChapter?> {
        val book = bookRow(user, bookId).toEngineBook()
        val source = sourceService.findByUrl(user, book.origin)?.source
            ?: throw NotFoundException("书源「${book.originName}」不存在")
        val chapter = index?.let { idx ->
            dbQuery {
                Chapters.selectAll().where { (Chapters.bookId eq bookId) and (Chapters.index eq idx) }.firstOrNull()
            }?.toChapter(book.bookUrl)
        }
        return Triple(source, book, chapter)
    }

    /** 正在获取的正文（同一章同时只向书源请求一次） */
    private val inflightContent = ConcurrentHashMap<String, CompletableDeferred<String>>()

    /**
     * 从书源获取正文。同一章节的并发请求合并为一次：音频 / 视频书源的正文请求常会触发书源后台的转码任务，
     * 重复请求会让后台同时跑多个任务（例如写同一个文件而失败）。
     */
    private suspend fun fetchContent(user: UserPrincipal, bookId: Long, book: Book, chapter: BookChapter): String {
        val key = "$bookId:${chapter.index}:${chapter.url}"
        val mine = CompletableDeferred<String>()
        val running = inflightContent.putIfAbsent(key, mine)
        if (running != null) return running.await()
        return try {
            fetchContentOnce(user, bookId, book, chapter).also { mine.complete(it) }
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inflightContent.remove(key, mine)
        }
    }

    private suspend fun fetchContentOnce(user: UserPrincipal, bookId: Long, book: Book, chapter: BookChapter): String {
        val stored = sourceService.findByUrl(user, book.origin)
            ?: throw NotFoundException("书源「${book.originName}」不存在，请换源")
        val nextUrl = dbQuery {
            Chapters.select(Chapters.url)
                .where { (Chapters.bookId eq bookId) and (Chapters.index eq chapter.index + 1) }
                .firstOrNull()?.get(Chapters.url)
        }
        val oldTitle = chapter.title
        val oldBookVar = book.variable
        val content = runEngine(user.id, 120_000) {
            WebBook.getContentAwait(stored.source, book, chapter, nextUrl, needSave = false)
        }
        dbQuery {
            // 不完整的正文与音视频书源的非可播放错误文案不缓存，下次打开时重新获取
            if (isCacheableChapterContent(book.type, content)) {
                ChapterContents.upsert {
                    it[ChapterContents.bookId] = bookId
                    it[index] = chapter.index
                    it[chapterUrl] = chapter.url
                    it[ChapterContents.content] = content
                    it[updatedAt] = System.currentTimeMillis()
                }
            }
            if (chapter.title != oldTitle || chapter.variable != null) {
                Chapters.update({ (Chapters.bookId eq bookId) and (Chapters.index eq chapter.index) }) {
                    it[title] = chapter.title
                    it[variable] = chapter.variable
                }
            }
            if (book.variable != oldBookVar) {
                Books.update({ Books.id eq bookId }) { it[variable] = book.variable }
            }
        }
        return content
    }

    /**
     * 预下载后续章节
     */
    suspend fun cacheChapters(user: UserPrincipal, bookId: Long, start: Int, count: Int): Int {
        val row = bookRow(user, bookId)
        val book = row.toEngineBook()
        if (LocalBookService.isLocal(book.origin)) return 0
        val cached = dbQuery {
            ChapterContents.select(ChapterContents.index).where { ChapterContents.bookId eq bookId }
                .map { it[ChapterContents.index] }.toSet()
        }
        val targets = dbQuery {
            Chapters.selectAll().where { Chapters.bookId eq bookId }
                .orderBy(Chapters.index, SortOrder.ASC)
                .filter { it[Chapters.index] >= start && it[Chapters.index] !in cached && !it[Chapters.isVolume] }
                .take(count.coerceIn(1, 200))
                .map { it.toChapter(book.bookUrl) }
        }
        var ok = 0
        for (c in targets) {
            runCatching { fetchContent(user, bookId, book, c) }.onSuccess { ok++ }
        }
        return ok
    }

    suspend fun clearCache(user: UserPrincipal, bookId: Long) {
        bookRow(user, bookId)
        dbQuery { ChapterContents.deleteWhere { ChapterContents.bookId eq bookId } }
    }

    /**
     * 保存阅读进度。
     * time 为空表示正在阅读（在线）的进度，按服务器当前时间记录并直接保存。
     * time 不为空表示离线期间记下的进度（上飞机、断网后补传）：一律按时间比较，比服务器上已有的进度旧则忽略，返回 false。
     * 不能把“时间接近现在”的离线进度当成在线进度直接覆盖，否则刚联网的设备会用较旧的位置盖掉较新的进度。
     */
    suspend fun saveProgress(user: UserPrincipal, bookId: Long, index: Int, pos: Int, title: String?, time: Long? = null, client: String? = null): Boolean {
        bookRow(user, bookId)
        val now = System.currentTimeMillis()
        // 客户端时间不能晚于服务器当前时间（避免手机时间不准导致以后的进度都被忽略）
        val t = time?.coerceAtMost(now) ?: now
        val n = dbQuery {
            Books.update({
                (Books.id eq bookId) and (Books.userId eq user.id) and
                    (if (time != null) Books.durChapterTime lessEq t else Op.TRUE)
            }) {
                it[durChapterIndex] = index
                it[durChapterPos] = pos
                it[durChapterTitle] = title
                it[durChapterTime] = t
                it[lastCheckCount] = 0
            }
        }
        if (n > 0) {
            try {
                onProgressSaved?.invoke(user, bookId)
            } catch (e: Exception) {
                org.slf4j.LoggerFactory.getLogger(ShelfService::class.java).warn("Progress callback failed: user={}, error={}", user.id, e.javaClass.simpleName)
            }
            progressEvents.publish(user.id, ProgressEvent(bookId, index, pos, title, t, client))
        }
        return n > 0
    }

    data class CoverSelection(val sourceId: Long = 0, val bookUrl: String = "")

    data class BookUpdate(
        val name: String? = null,
        val author: String? = null,
        val groupId: Long? = null,
        val inShelf: Boolean? = null,
        val customCoverUrl: String? = null,
        val coverSelection: CoverSelection? = null,
        val customIntro: String? = null,
        val canUpdate: Boolean? = null,
        val order: Int? = null,
        val reSegment: Boolean? = null,
        val removeSameTitle: Boolean? = null,
        val useReplaceRule: Boolean? = null,
    )

    suspend fun update(user: UserPrincipal, bookId: Long, u: BookUpdate, resolvedCover: String? = null): BookDto {
        val row = bookRow(user, bookId)
        if (!u.customCoverUrl.isNullOrBlank() && u.customCoverUrl != row[Books.customCoverUrl]) {
            throw BadRequestException("请通过换封面从书源选择封面")
        }
        // 正文处理开关写进 readConfig（按 JSON 合并，保留 App 备份里其他的字段）
        val readConfig = if (u.reSegment == null && u.removeSameTitle == null && u.useReplaceRule == null) null else {
            val obj = row[Books.readConfig]?.let { runCatching { com.google.gson.JsonParser.parseString(it).asJsonObject }.getOrNull() }
                ?: com.google.gson.JsonObject()
            u.reSegment?.let { obj.addProperty("reSegment", it) }
            u.removeSameTitle?.let { obj.addProperty("removeSameTitle", it) }
            u.useReplaceRule?.let { obj.addProperty("useReplaceRule", it) }
            obj.toString()
        }
        dbQuery {
            Books.update({ Books.id eq bookId }) {
                u.name?.takeIf { n -> n.isNotBlank() }?.let { v -> it[name] = v.take(255) }
                u.author?.let { v -> it[author] = v.take(255) }
                u.groupId?.let { v -> it[groupId] = v }
                u.inShelf?.let { v -> it[inShelf] = v }
                (resolvedCover ?: u.customCoverUrl)?.let { v -> it[customCoverUrl] = v.ifBlank { null } }
                u.customIntro?.let { v -> it[customIntro] = v.ifBlank { null } }
                u.canUpdate?.let { v -> it[canUpdate] = v }
                u.order?.let { v -> it[order] = v }
                readConfig?.let { v -> it[Books.readConfig] = v }
            }
        }
        return getBook(user, bookId)
    }

    /** 书架手动排序：按 [ids] 的顺序写入 order（只修改自己的书） */
    suspend fun saveOrder(user: UserPrincipal, ids: List<Long>) {
        dbQuery {
            ids.forEachIndexed { i, id ->
                Books.update({ (Books.id eq id) and (Books.userId eq user.id) }) { it[order] = i }
            }
        }
    }

    suspend fun delete(user: UserPrincipal, bookId: Long) {
        val row = bookRow(user, bookId)
        if (LocalBookService.isLocal(row[Books.origin])) localBooks.deleteFile(user.id, row[Books.bookUrl])
        dbQuery {
            Books.deleteWhere { Books.id eq bookId }
            Chapters.deleteWhere { Chapters.bookId eq bookId }
            ChapterContents.deleteWhere { ChapterContents.bookId eq bookId }
            Bookmarks.deleteWhere { Bookmarks.bookId eq bookId }
        }
    }

    /**
     * 换源：用新书源的书替换当前书籍，保留阅读进度
     */
    suspend fun changeSource(user: UserPrincipal, bookId: Long, req: OpenBookRequest): BookDto =
        lock(bookId).withLock { changeSourceLocked(user, bookId, req) }

    private suspend fun changeSourceLocked(user: UserPrincipal, bookId: Long, req: OpenBookRequest): BookDto {
        val row = bookRow(user, bookId)
        val old = row.toEngineBook()
        if (LocalBookService.isLocal(old.origin)) throw BadRequestException("本地书籍不能换源")
        sourceService.requireTrustedUrls(user, req.bookUrl, req.tocUrl, req.coverUrl)
        val stored = (req.sourceId?.let { runCatching { sourceService.get(user, it) }.getOrNull() }
            ?: sourceService.findByUrl(user, req.origin))
            ?: throw NotFoundException("书源不存在")
        val newBook = Book(
            bookUrl = req.bookUrl,
            origin = stored.source.bookSourceUrl,
            originName = stored.source.bookSourceName,
            name = req.name.ifBlank { old.name },
            author = req.author.ifBlank { old.author },
            coverUrl = req.coverUrl,
            intro = req.intro,
            kind = req.kind,
            tocUrl = req.tocUrl ?: "",
            variable = req.variable,
        )
        val chapters = runEngine(user.id, 180_000) {
            WebBook.getBookInfoAwait(stored.source, newBook, canReName = false)
            WebBook.getChapterListAwait(stored.source, newBook).getOrThrow()
        }
        val durIndex = io.legado.app.help.book.BookHelp.getDurChapter(
            old.durChapterIndex, old.durChapterTitle, chapters, old.totalChapterNum
        )
        newBook.durChapterIndex = durIndex
        newBook.durChapterTitle = chapters.getOrNull(durIndex)?.title
        // 同一用户可能已有这个 bookUrl 的临时记录，先删除；书架上已有这本书时不能换成它
        dbQuery {
            val onShelf = Books.select(Books.id).where {
                (Books.userId eq user.id) and (Books.bookUrl eq newBook.bookUrl) and (Books.inShelf eq true) and
                    (Books.id neq bookId)
            }.any()
            if (onShelf) throw BadRequestException("书架上已有这个书源的同一本书")
            val temporaryIds = Books.select(Books.id).where {
                (Books.userId eq user.id) and (Books.bookUrl eq newBook.bookUrl) and (Books.inShelf eq false) and
                    (Books.id neq bookId)
            }.map { it[Books.id].value }
            if (temporaryIds.isNotEmpty()) {
                Books.deleteWhere { Books.id inList temporaryIds }
                Chapters.deleteWhere { Chapters.bookId inList temporaryIds }
                ChapterContents.deleteWhere { ChapterContents.bookId inList temporaryIds }
                Bookmarks.deleteWhere { Bookmarks.bookId inList temporaryIds }
            }
            Books.update({ Books.id eq bookId }) {
                writeBook(it, newBook)
                it[durChapterIndex] = durIndex
                it[durChapterTitle] = newBook.durChapterTitle
                it[durChapterPos] = 0
            }
            ChapterContents.deleteWhere { ChapterContents.bookId eq bookId }
            saveChapters(bookId, chapters)
        }
        return getBook(user, bookId)
    }

    /** 清理长期未访问的临时书籍（未加入书架） */
    suspend fun cleanupTemporary(days: Int = 7) {
        val before = System.currentTimeMillis() - days * 86400_000L
        dbQuery {
            val ids = Books.select(Books.id)
                .where { (Books.inShelf eq false) and (Books.durChapterTime less before) }
                .map { it[Books.id].value }
            ids.forEach { id ->
                Books.deleteWhere { Books.id eq id }
                Chapters.deleteWhere { Chapters.bookId eq id }
                ChapterContents.deleteWhere { ChapterContents.bookId eq id }
            }
        }
    }

    /** 获取书籍对应的引擎对象和书源（图片代理解密用） */
    suspend fun engineBook(user: UserPrincipal, bookId: Long): Book = bookRow(user, bookId).toEngineBook()

    /** 获取当前用户指定章节的引擎对象（图片代理透传章节 Referer 与 imageDecode 章节上下文用） */
    suspend fun engineChapter(user: UserPrincipal, bookId: Long, index: Int): BookChapter? {
        val book = bookRow(user, bookId).toEngineBook()
        return dbQuery {
            Chapters.selectAll().where { (Chapters.bookId eq bookId) and (Chapters.index eq index) }.firstOrNull()
        }?.toChapter(book.bookUrl)
    }

    // ---------------- 分组 ----------------

    suspend fun groups(user: UserPrincipal): List<GroupDto> = dbQuery {
        BookGroups.selectAll().where { BookGroups.userId eq user.id }
            .orderBy(BookGroups.order to SortOrder.ASC, BookGroups.id to SortOrder.ASC)
            .map { GroupDto(it[BookGroups.id].value, it[BookGroups.name], it[BookGroups.order]) }
    }

    suspend fun saveGroup(user: UserPrincipal, id: Long?, name: String, order: Int): GroupDto {
        if (name.isBlank()) throw BadRequestException("分组名不能为空")
        val gid = dbQuery {
            if (id == null) {
                BookGroups.insertAndGetId {
                    it[userId] = user.id
                    it[BookGroups.name] = name.take(64)
                    it[BookGroups.order] = order
                }.value
            } else {
                val n = BookGroups.update({ (BookGroups.id eq id) and (BookGroups.userId eq user.id) }) {
                    it[BookGroups.name] = name.take(64)
                    it[BookGroups.order] = order
                }
                if (n == 0) throw NotFoundException()
                id
            }
        }
        return GroupDto(gid, name, order)
    }

    suspend fun deleteGroup(user: UserPrincipal, id: Long) {
        dbQuery {
            BookGroups.deleteWhere { (BookGroups.id eq id) and (BookGroups.userId eq user.id) }
            Books.update({ (Books.userId eq user.id) and (Books.groupId eq id) }) { it[groupId] = 0 }
        }
    }
}
