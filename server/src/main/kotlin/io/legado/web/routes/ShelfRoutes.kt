package io.legado.web.routes

import io.ktor.server.http.content.LocalFileContent
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.utils.io.readAvailable
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.cacheControl
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.legado.web.ErrorResponse
import io.legado.app.utils.GSON
import io.legado.web.auth.AUTH_JWT
import io.legado.web.auth.BadRequestException
import io.legado.web.auth.user
import io.legado.web.db.UserPrefs
import io.legado.web.db.dbQuery
import io.legado.web.i18n.Messages
import io.legado.web.service.LocalBookService
import io.legado.web.service.OpenBookRequest
import io.legado.web.service.ProxyService
import io.legado.web.service.ReplaceRuleDto
import io.legado.web.service.ReplaceRuleService
import io.legado.web.service.SearchService
import io.legado.web.service.ShelfService
import io.legado.web.service.UpstreamImageException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

/** time：客户端记录进度的时间（毫秒）。离线阅读同步时传入，比服务器上的进度旧就忽略 */
data class ImageClickRequest(val src: String = "")
data class SourceCallbackRequest(val event: String = "", val index: Int? = null, val result: String? = null)
/** time：客户端记录进度的时间（毫秒）。离线阅读同步时传入，比服务器上的进度旧就忽略 */
data class ProgressRequest(val index: Int = 0, val pos: Int = 0, val title: String? = null, val time: Long? = null)
data class GroupRequest(val name: String = "", val order: Int = 0)
data class CacheRequest(val start: Int = 0, val count: Int = 50)
data class IdsRequest(val ids: List<Long> = emptyList())

private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val refreshingUsers: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

data class TxtTocRequest(val tocUrl: String = "")

data class OrderRequest(val ids: List<Long> = emptyList())

fun Route.shelfRoutes(
    shelfService: ShelfService,
    searchService: SearchService,
    replaceService: ReplaceRuleService,
    proxyService: ProxyService,
    configService: io.legado.web.service.SourceConfigService,
    reviewService: io.legado.web.service.ReviewService,
    localBookService: LocalBookService,
) {
    authenticate(AUTH_JWT) {
        route("/api/shelf") {
            get { call.respond(shelfService.shelf(call.user)) }

            /** 打开书籍（可选加入书架） */
            post("/open") {
                val req = call.receive<OpenBookRequest>()
                call.respondLong { shelfService.open(call.user, req) }
            }
            /** 手动排序：请求体为按新顺序排列的书籍 id */
            put("/order") {
                val ids = call.receive<OrderRequest>().ids
                shelfService.saveOrder(call.user, ids.take(5000))
                call.respond(OkResponse())
            }
            /** 刷新书架所有书籍的目录（后台执行） */
            post("/refresh") {
                val u = call.user
                val books = shelfService.shelf(u).filter { it.canUpdate && !it.isLocal }
                if (!refreshingUsers.add(u.id)) {
                    call.respond(OkResponse(message = "书架正在更新中"))
                    return@post
                }
                backgroundScope.launch {
                    try {
                        val limit = kotlinx.coroutines.sync.Semaphore(4)
                        kotlinx.coroutines.coroutineScope {
                            books.forEach { book -> launch {
                                limit.acquire()
                                try { shelfService.refreshToc(u, book.id) }
                                catch (error: kotlinx.coroutines.CancellationException) { throw error }
                                catch (error: Exception) { org.slf4j.LoggerFactory.getLogger("ShelfRefresh").info("书架更新失败: {}", book.id, error) }
                                finally { limit.release() }
                            } }
                        }
                    } finally { refreshingUsers.remove(u.id) }
                }
                call.respond(OkResponse(message = "已开始更新 ${books.size} 本书"))
            }
            get("/{id}") { call.respond(shelfService.getBook(call.user, call.longParam("id"))) }
            patch("/{id}") {
                val user = call.user
                val id = call.longParam("id")
                val update = call.receive<ShelfService.BookUpdate>()
                call.respondLong {
                    val cover = update.coverSelection?.let { selection ->
                        val name = shelfService.getBook(user, id).name
                        searchService.searchInSource(user, selection.sourceId, name, 1)
                            .firstOrNull { it.bookUrl == selection.bookUrl && it.name == name && !it.coverUrl.isNullOrBlank() }
                            ?.coverUrl ?: throw BadRequestException("没有在书源里找到这本书的封面")
                    }
                    shelfService.update(user, id, update, cover)
                }
            }
            delete("/{id}") {
                shelfService.delete(call.user, call.longParam("id"))
                call.respond(OkResponse())
            }
            post("/{id}/refresh") {
                val info = call.request.queryParameters["info"] == "true"
                call.respondLong { shelfService.refreshToc(call.user, call.longParam("id"), info) }
            }
            // 本地 TXT 指定目录规则重新分章：tocUrl 为“规则 + 分隔符 + js 处理”（与 App 相同），空字符串表示自动选择
            post("/{id}/txt-toc") {
                val req = call.receive<TxtTocRequest>()
                call.respond(shelfService.refreshToc(call.user, call.longParam("id"), txtTocUrl = req.tocUrl))
            }
            get("/{id}/chapters") {
                call.respondLong { shelfService.chapters(call.user, call.longParam("id")) }
            }
            /** 书内全文搜索：?q=关键字 */
            get("/{id}/search") {
                val q = call.request.queryParameters["q"].orEmpty()
                call.respond(shelfService.searchBook(call.user, call.longParam("id"), q))
            }
            get("/{id}/content/{index}") {
                val refresh = call.request.queryParameters["refresh"] == "true"
                call.respondLong { shelfService.content(call.user, call.longParam("id"), call.intParam("index"), refresh) }
            }
            // ---------- 本地书籍（EPUB / TXT） ----------
            get("/local/info") { call.respond(localBookService.info(call.user)) }
            /** 上传：请求体为文件内容，name 为原文件名；PDF 另带 pages（浏览器用 pdf.js 读出的页数） */
            post("/local") {
                val u = call.user
                val limit = localBookService.uploadLimit(u)
                val name = call.request.queryParameters["name"].orEmpty()
                val groupId = call.request.queryParameters["groupId"]?.toLongOrNull() ?: 0
                call.request.contentLength()?.let { if (it > limit) throw BadRequestException("文件过大（最大 ${limit / 1024 / 1024}MB）") }
                val tmp = java.io.File.createTempFile("upload-", ".tmp")
                try {
                    val channel = call.receiveChannel()
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = channel.readAvailable(buf, 0, minOf(buf.size.toLong(), limit - total + 1).toInt())
                            if (n < 0) break
                            total += n
                            if (total > limit) throw BadRequestException("文件过大（最大 ${limit / 1024 / 1024}MB）")
                            out.write(buf, 0, n)
                        }
                    }
                    val pages = call.request.queryParameters["pages"]?.toIntOrNull()
                    val result = localBookService.importUpload(u, tmp, name, LocalBookService.ImportOptions(groupId, pdfPages = pages))
                    call.respond(if (result is LocalBookService.ArchiveImportResult) result.copy(
                        skipped = result.skipped.map { it.copy(reason = Messages.translate(call, it.reason)) },
                    ) else result)
                } finally {
                    tmp.delete()
                }
            }
            get("/{id}/local/image") {
                val u = call.user
                val bookUrl = shelfService.localBookUrl(u, call.longParam("id"))
                val (bytes, type) = localBookService.image(u.id, bookUrl, call.request.queryParameters["p"].orEmpty())
                respondLocalImage(call, bytes, type)
            }
            /** PDF 原文件：页面在浏览器里用 pdf.js 渲染 */
            get("/{id}/local/file") {
                val u = call.user
                val bookUrl = shelfService.localBookUrl(u, call.longParam("id"))
                val file = localBookService.pdfFile(u.id, bookUrl)
                call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.respond(LocalFileContent(file, ContentType.Application.Pdf))
            }
            /** PDF 封面：浏览器渲染第一页后上传（请求体为 JPEG / PNG） */
            post("/{id}/local/cover") {
                val u = call.user
                val id = call.longParam("id")
                val bookUrl = shelfService.localBookUrl(u, id)
                call.request.contentLength()?.let { if (it > 3 * 1024 * 1024) throw BadRequestException("封面图片过大") }
                val bytes = call.receiveChannel().readRemaining(3L * 1024 * 1024 + 1).readByteArray()
                localBookService.saveCover(u.id, bookUrl, bytes)
                call.respond(shelfService.setLocalCover(u, id))
            }
            get("/{id}/local/cover") {
                val u = call.user
                val bookUrl = shelfService.localBookUrl(u, call.longParam("id"))
                val (bytes, type) = localBookService.cover(u.id, bookUrl)
                respondLocalImage(call, bytes, type)
            }

            // ---------- 原生段评（书源 ruleReview）：para 为段落序号（从 1 开始，-1 为本章说） ----------
            get("/{id}/review/{index}/summary") {
                call.respond(reviewService.summary(call.user, call.longParam("id"), call.intParam("index")))
            }
            get("/{id}/review/{index}/detail") {
                val q = call.request.queryParameters
                call.respond(
                    reviewService.detail(
                        call.user, call.longParam("id"), call.intParam("index"),
                        q["para"]?.toIntOrNull() ?: throw BadRequestException("缺少 para"),
                        q["paraData"], q["page"]?.toIntOrNull() ?: 1, q["cursor"],
                    )
                )
            }
            get("/{id}/review/{index}/replies") {
                val q = call.request.queryParameters
                call.respond(
                    reviewService.replies(
                        call.user, call.longParam("id"), call.intParam("index"),
                        q["para"]?.toIntOrNull() ?: throw BadRequestException("缺少 para"),
                        q["paraData"], q["reviewId"].orEmpty(), q["page"]?.toIntOrNull() ?: 1,
                    )
                )
            }
            /** 点击正文图片（段评、本章说等），body: { src } —— src 必须是本章正文中的图片地址 */
            post("/{id}/content/{index}/click") {
                val src = call.receive<ImageClickRequest>().src
                val (source, book, chapter) = shelfService.imageClickContext(call.user, call.longParam("id"), call.intParam("index"), src)
                call.respondLong { configService.clickImage(call.user, source, book, chapter, src) }
            }
            /** 书源事件回调（callBackJs：自定义按钮、阅读开始/结束、点击标签等），仅允许白名单事件并执行书源自身回调规则 */
            post("/{id}/callback") {
                val req = call.receive<SourceCallbackRequest>()
                val bookId = call.longParam("id")
                val (source, book, chapter) = shelfService.callbackContext(call.user, bookId, req.index)
                call.respondLong { configService.runSourceCallback(call.user, source, book, chapter, req.event, req.result) }
            }
            put("/{id}/progress") {
                val req = call.receive<ProgressRequest>()
                val applied = shelfService.saveProgress(call.user, call.longParam("id"), req.index, req.pos, req.title, req.time, call.request.headers["X-Client-Id"])
                call.respond(OkResponse(message = if (applied) null else "服务器上的进度更新，已忽略"))
            }
            post("/{id}/cache") {
                val req = call.receive<CacheRequest>()
                val u = call.user
                val id = call.longParam("id")
                backgroundScope.launch { shelfService.cacheChapters(u, id, req.start, req.count) }
                call.respond(OkResponse(message = "已开始缓存"))
            }
            delete("/{id}/cache") {
                shelfService.clearCache(call.user, call.longParam("id"))
                call.respond(OkResponse())
            }
            post("/{id}/change-source") {
                val req = call.receive<OpenBookRequest>()
                call.respondLong { shelfService.changeSource(call.user, call.longParam("id"), req) }
            }
        }

        route("/api/groups") {
            get { call.respond(shelfService.groups(call.user)) }
            post {
                val req = call.receive<GroupRequest>()
                call.respond(shelfService.saveGroup(call.user, null, req.name, req.order))
            }
            put("/{id}") {
                val req = call.receive<GroupRequest>()
                call.respond(shelfService.saveGroup(call.user, call.longParam("id"), req.name, req.order))
            }
            delete("/{id}") {
                shelfService.deleteGroup(call.user, call.longParam("id"))
                call.respond(OkResponse())
            }
        }

        route("/api/replace-rules") {
            get { call.respond(replaceService.list(call.user.id)) }
            post { call.respond(replaceService.save(call.user.id, call.receive<ReplaceRuleDto>())) }
            post("/import") {
                call.respond(mapOf("count" to replaceService.import(call.user.id, call.receiveText())))
            }
            post("/delete") {
                replaceService.delete(call.user.id, call.receive<IdsRequest>().ids)
                call.respond(OkResponse())
            }
        }

        /** 用户偏好（阅读设置等，JSON 字符串） */
        route("/api/prefs") {
            get("/{key}") {
                val key = call.parameters["key"]!!
                // 以 _ 开头的是服务端内部使用的配置（如 WebDAV 账号），不通过此接口读写
                if (key.startsWith("_") || key == io.legado.web.service.SettingService.CLOAK_BROWSER_SITES) throw BadRequestException("无效的 key")
                val v = dbQuery {
                    UserPrefs.selectAll().where { (UserPrefs.userId eq call.user.id) and (UserPrefs.key eq key) }
                        .firstOrNull()?.get(UserPrefs.value)
                }
                call.respond(mapOf("value" to v))
            }
            put("/{key}") {
                val key = call.parameters["key"]!!
                if (key.length > 64) throw BadRequestException("key 过长")
                if (key.startsWith("_") || key == io.legado.web.service.SettingService.CLOAK_BROWSER_SITES) throw BadRequestException("无效的 key")
                val body = call.receiveText()
                if (key.startsWith("readerBg_")) {
                    if (body.length > 2800000) throw BadRequestException("图片不能超过 2MB")
                    val image = com.google.gson.JsonParser.parseString(body).asString
                    if (image.isNotEmpty()) {
                        val prefix = "data:image/jpeg;base64,"
                        if (!image.startsWith(prefix)) throw BadRequestException("只支持 JPEG 图片")
                        val bytes = try { java.util.Base64.getDecoder().decode(image.removePrefix(prefix)) }
                            catch (e: IllegalArgumentException) { throw BadRequestException("图片格式无效") }
                        if (bytes.size > 2 * 1024 * 1024) throw BadRequestException("图片不能超过 2MB")
                        if (bytes.size < 3 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() || bytes[2] != 0xff.toByte()) {
                            throw BadRequestException("图片格式无效")
                        }
                    }
                } else if (body.length > 64 * 1024) throw BadRequestException("内容过大")
                val uid = call.user.id
                dbQuery {
                    UserPrefs.upsert {
                        it[userId] = uid
                        it[UserPrefs.key] = key
                        it[value] = body
                    }
                }
                call.respond(OkResponse())
            }
        }

        /**
         * 图片代理：/api/proxy/image?url=&sourceId=&bookId=&cover=true&token=
         */
        get("/api/proxy/image") {
            val q = call.request.queryParameters
            val img = try {
                val url = q["url"] ?: throw BadRequestException("缺少 url")
                proxyService.image(
                    call.user, url, q["sourceId"]?.toLongOrNull(), q["origin"],
                    q["bookId"]?.toLongOrNull(), q["cover"] == "true",
                    q["chapterIndex"]?.toIntOrNull(),
                    q["refresh"] == "true" || q["refresh"] == "1",
                    q["rssSourceId"]?.toLongOrNull(),
                )
            } catch (error: UpstreamImageException) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondText(
                    GSON.toJson(ErrorResponse(Messages.translate(call, error.message.orEmpty()))),
                    ContentType.Application.Json,
                    HttpStatusCode.fromValue(error.status),
                )
                return@get
            } catch (error: Exception) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                throw error
            }
            if (img.maxAgeSeconds > 0) {
                call.response.cacheControl(CacheControl.MaxAge(maxAgeSeconds = img.maxAgeSeconds, visibility = CacheControl.Visibility.Private))
            } else call.response.header(HttpHeaders.CacheControl, "no-store")
            // 书源图片可能是 SVG（段评气泡等），直接打开代理地址时禁止其中的脚本在本站运行
            call.response.header("Content-Security-Policy", "sandbox; default-src 'none'; img-src data:; style-src 'unsafe-inline'")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondBytes(img.bytes, ContentType.parse(img.contentType))
        }
    }
}

/** 本地书籍中的图片：只输出图片类型；SVG 等直接打开时禁止其中的脚本在本站运行 */
private suspend fun respondLocalImage(call: io.ktor.server.application.ApplicationCall, bytes: ByteArray, type: String) {
    call.response.cacheControl(CacheControl.MaxAge(maxAgeSeconds = 7 * 86400, visibility = CacheControl.Visibility.Private))
    call.localImageSecurityHeaders()
    call.respondBytes(bytes, ContentType.parse(type))
}

internal fun io.ktor.server.application.ApplicationCall.localImageSecurityHeaders() {
    response.header("Content-Security-Policy", "sandbox; default-src 'none'; img-src data:; style-src 'unsafe-inline'")
    response.header("X-Content-Type-Options", "nosniff")
}
