package io.legado.app.help.source

import io.legado.app.data.entities.BaseSource
import io.legado.app.help.engine.EngineContext
import io.legado.app.model.Debug
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.NetworkUtils

/**
 * Android 版 SourceHelp 中与书源脚本相关的部分（其余为数据库操作，服务端由 Web 层负责）
 */
object SourceHelp {

    interface VideoPlayerHandler {
        /**
         * 站内打开视频播放器（java.openVideoPlayer）。
         * @return true 表示已交由站内播放器处理；false 时退回 openUrls 外部打开
         */
        fun openVideoPlayer(source: BaseSource?, url: String, title: String, isFloat: Boolean): Boolean
    }

    @Volatile
    var videoPlayerHandler: VideoPlayerHandler? = null

    private fun normalizeVideoUrl(source: BaseSource?, rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", true)) return trimmed
        val matcher = AnalyzeUrl.paramPattern.matcher(trimmed)
        val (base, suffix) = if (matcher.find()) {
            trimmed.substring(0, matcher.start()).trim() to trimmed.substring(matcher.start())
        } else {
            trimmed to ""
        }
        val resolved = when {
            base.startsWith("http://", true) || base.startsWith("https://", true) -> base
            base.startsWith("//") -> {
                val scheme = source?.getKey()?.trim()?.takeIf { it.startsWith("http://", true) }?.let { "http:" } ?: "https:"
                "$scheme$base"
            }
            !base.contains(":") -> NetworkUtils.getAbsoluteURL(source?.getKey(), base)
            else -> base
        }
        return resolved + suffix
    }

    /** 网页版：优先调用站内视频播放器，无活动页面时退回新标签页打开 */
    fun openVideoPlayer(source: BaseSource?, url: String, title: String?, isFloat: Boolean) {
        val target = normalizeVideoUrl(source, url)
        val safeTitle = title.orEmpty()
        val playable = target.startsWith("http://", true) ||
            target.startsWith("https://", true) ||
            target.startsWith("data:", true)
        if (playable) {
            if (videoPlayerHandler?.openVideoPlayer(source, target, safeTitle, isFloat) == true) {
                EngineContext.current?.openedBrowser = true
            } else if (target.startsWith("http://", true) || target.startsWith("https://", true)) {
                EngineContext.current?.openUrls?.add(target)
            }
        }
        Debug.log(source?.getKey(), "⇒请求播放视频（$safeTitle）: ${target.take(200)}")
    }
}
