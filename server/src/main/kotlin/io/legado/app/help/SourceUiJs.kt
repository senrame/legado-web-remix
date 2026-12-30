package io.legado.app.help

import android.webkit.JavascriptInterface
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.help.engine.EngineContext
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.model.analyzeRule.AnalyzeRule
import java.net.URL

/**
 * 书源登录界面 / 发现页控件中按钮脚本的 `java` 对象，对应阅读 App 的 SourceLoginJsExtensions（继承 RssJsExtensions）。
 * 界面相关的调用（刷新界面、更新表单、复制文本）记录到 [EngineContext]，由前端处理。
 */
@Suppress("unused")
class SourceUiJs(private val source: BaseSource) : JsExtensions {

    override fun getSource(): BaseSource = source

    override fun getTag(): String = source.getTag()

    private val analyzeRule by lazy { AnalyzeRule(source = source) }

    /** 读写当前用户在当前书源下的变量（与 Android RssJsExtensions.put/get 一致，互通 source.put/get） */
    @JavascriptInterface
    fun put(key: String, value: String?): String = source.put(key, value.orEmpty())

    @JavascriptInterface
    fun get(key: String): String = source.get(key)

    @JavascriptInterface
    @JvmOverloads
    fun setContent(content: Any?, baseUrl: String? = null): AnalyzeRule = analyzeRule.setContent(content, baseUrl)

    @JavascriptInterface
    fun setBaseUrl(baseUrl: String?): AnalyzeRule = analyzeRule.setBaseUrl(baseUrl)

    @JavascriptInterface
    fun setRedirectUrl(url: String): URL? = analyzeRule.setRedirectUrl(url)

    @JvmOverloads
    fun getStringList(rule: String?, mContent: Any? = null, isUrl: Boolean = false): List<String>? =
        analyzeRule.getStringList(rule, mContent, isUrl)

    @JvmOverloads
    fun getString(ruleStr: String?, mContent: Any? = null, isUrl: Boolean = false): String =
        analyzeRule.getString(ruleStr, mContent, isUrl)

    @JavascriptInterface
    fun getString(ruleStr: String?, unescape: Boolean): String = analyzeRule.getString(ruleStr, unescape)

    fun getElement(ruleStr: String): Any? = analyzeRule.getElement(ruleStr)

    fun getElements(ruleStr: String): List<Any> = analyzeRule.getElements(ruleStr)

    /** 更新登录界面表单的值 */
    fun upLoginData(data: Map<String, Any?>?) {
        data ?: return
        EngineContext.current?.uiData?.putAll(data.mapValues { it.value?.toString() })
    }

    /** 重新渲染登录界面 */
    @JvmOverloads
    fun reLoginView(deltaUp: Boolean = false) {
        EngineContext.current?.events?.add("reLoginView")
    }

    /** 重新生成发现页 */
    fun refreshExplore() {
        (source as? BookSource)?.clearExploreKindsCache()
        EngineContext.current?.events?.add("refreshExplore")
    }

    /** 复制文本：交给前端写入剪贴板 */
    fun copyText(text: String) {
        EngineContext.current?.clipboard = text
    }

    /** 朗读引擎缓存，网页版无此功能 */
    fun clearTtsCache() = Unit
}
