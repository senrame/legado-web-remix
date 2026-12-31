package io.legado.app.help.source

import com.script.ScriptBindings
import com.script.SharedGlobalStateHandle
import com.script.SharedGlobalStateKey
import com.script.rhino.runScriptWithContext
import io.legado.app.constant.BookSourceType
import io.legado.app.constant.BookType
import io.legado.app.constant.SourceType
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.rule.ExploreKind
import io.legado.app.help.CacheManager
import io.legado.app.help.engine.EngineContext
import io.legado.app.model.SharedJsScope
import io.legado.app.utils.GSON
import io.legado.app.utils.InfoMap
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.printOnDebug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

fun BaseSource.getShareScope(
    coroutineContext: CoroutineContext? = null,
    state: SharedGlobalStateHandle? = getSharedGlobalStateKey(),
): ScriptBindings? = state?.libraryScope { SharedJsScope.createLibraryScope(state.library, coroutineContext) }

fun BaseSource.getSharedGlobalStateKey(): SharedGlobalStateHandle? {
    val key = jsLibStateKey() ?: return null
    val context = EngineContext.current ?: return SharedGlobalStateHandle(key.library)
    return if (context.userId > 0 && key.sourceId != null) {
        ScriptBindings.getSharedGlobalStateHandle(context.userId, key)
    } else {
        context.transientJsLibStates.computeIfAbsent(key) { SharedGlobalStateHandle(key.library) }
    }
}

fun BaseSource.clearSharedGlobalState() {
    val key = jsLibStateKey() ?: return
    val context = EngineContext.current ?: return
    if (context.userId > 0 && key.sourceId != null) {
        ScriptBindings.removeSharedGlobalState(context.userId, key)
    } else {
        context.transientJsLibStates.remove(key)
    }
}

private fun BaseSource.jsLibStateKey(): SharedGlobalStateKey? {
    val library = jsLib?.takeIf { it.isNotBlank() } ?: return null
    return SharedGlobalStateKey(javaClass, storedJsLibSourceId(), getKey(), library)
}

internal fun BaseSource.storedJsLibSourceId(): Long? = when (this) {
    is BookSource -> runtimeId
    is RssSource -> runtimeId
    is HttpTTS -> id.takeIf { it > 0 }
    else -> null
}
fun BaseSource.getSourceType(): Int {
    return when (this) {
        is BookSource -> SourceType.book
        else -> SourceType.rss
    }
}

// ---------------- 发现分类（服务端：缓存按用户隔离，放在 CacheManager 中） ----------------

private fun BookSource.getExploreKindsKey(): String {
    return "exploreKinds_" + MD5Utils.md5Encode(bookSourceUrl + exploreUrl)
}

/**
 * 当前用户在该书源发现页控件上的取值（与阅读 App 的 InfoMap 一致，持久化在 infoMap_<源地址>）
 */
fun BookSource.exploreInfoMap(): InfoMap = InfoMap(bookSourceUrl)

suspend fun BookSource.exploreKinds(infoMap: InfoMap = exploreInfoMap()): List<ExploreKind> {
    val exploreUrl = exploreUrl
    if (exploreUrl.isNullOrBlank()) {
        return emptyList()
    }
    val exploreKindsKey = getExploreKindsKey()
    val kinds = arrayListOf<ExploreKind>()
    withContext(Dispatchers.IO) {
        kotlin.runCatching {
            val ruleStr = when {
                exploreUrl.startsWith("@js:", true) -> {
                    CacheManager.get(exploreKindsKey)?.takeIf { it.isNotBlank() } ?: runScriptWithContext {
                        evalJS(exploreUrl.substring(4)) {
                            put("infoMap", infoMap)
                        }.toString().trim()
                    }.also {
                        CacheManager.put(exploreKindsKey, it)
                    }
                }

                exploreUrl.startsWith("<js>", true) -> {
                    CacheManager.get(exploreKindsKey)?.takeIf { it.isNotBlank() } ?: runScriptWithContext {
                        evalJS(exploreUrl.substring(4, exploreUrl.lastIndexOf("<"))) {
                            put("infoMap", infoMap)
                        }.toString().trim()
                    }.also {
                        CacheManager.put(exploreKindsKey, it)
                    }
                }

                else -> exploreUrl
            }
            if (ruleStr.isJsonArray()) {
                parseExploreKindsJson(ruleStr).let {
                    kinds.addAll(it)
                }
            } else {
                ruleStr.split("(&&|\n)+".toRegex()).forEach { kindStr ->
                    val kindCfg = kindStr.split("::")
                    kinds.add(ExploreKind(kindCfg.first(), kindCfg.getOrNull(1)))
                }
            }
        }.onFailure {
            kinds.add(ExploreKind("ERROR:${it.localizedMessage}", it.stackTraceToString()))
            it.printOnDebug()
        }
    }
    return kinds
}

fun BookSource.clearExploreKindsCache() {
    CacheManager.delete(getExploreKindsKey())
}

/**
 * 解析发现分类 JSON 数组：兼容部分真实书源数组末尾多余逗号（Gson 宽松模式下会解析出尾随 null）。
 */
internal fun parseExploreKindsJson(json: String): List<ExploreKind> {
    return GSON.fromJsonArray<ExploreKind>(json).getOrElse { err ->
        val parsed = runCatching {
            val type = com.google.gson.reflect.TypeToken.getParameterized(List::class.java, ExploreKind::class.java).type
            (GSON.fromJson<List<ExploreKind?>>(json, type) ?: emptyList()).filterNotNull()
        }.getOrNull()
        if (!parsed.isNullOrEmpty()) parsed else throw err
    }
}

fun BookSource.exploreKindsJson(): String {
    return CacheManager.get(getExploreKindsKey())?.takeIf { it.isJsonArray() }
        ?: exploreUrl.takeIf { it.isJsonArray() }
        ?: ""
}

fun BookSource.getBookType(): Int {
    return when (bookSourceType) {
        BookSourceType.file -> BookType.text or BookType.webFile
        BookSourceType.image -> BookType.image
        BookSourceType.audio -> BookType.audio
        BookSourceType.video -> BookType.video
        else -> BookType.text
    }
}
