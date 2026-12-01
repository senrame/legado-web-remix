package io.legado.app.data.entities

data class RssSource(
    val sourceUrl: String = "",
    val sourceName: String = "",
    val sourceGroup: String? = null,
    val enabled: Boolean = true,
    val singleUrl: Boolean = false,
    val sortUrl: String? = null,
    val ruleArticles: String? = null,
    val ruleTitle: String? = null,
    val ruleLink: String? = null,
    val rulePubDate: String? = null,
    val ruleDescription: String? = null,
    val ruleImage: String? = null,
    val ruleNextPage: String? = null,
    val ruleContent: String? = null,
    val ruleVideo: String? = null,
    val enableJs: Boolean = false,
    val loadWithBaseUrl: Boolean = true,
    val preloadJs: String? = null,
    val injectJs: String? = null,
    val startHtml: String? = null,
    val customOrder: Int = 0,
    override var concurrentRate: String? = null,
    override var loginUrl: String? = null,
    override var loginUi: String? = null,
    override var header: String? = null,
    override var enabledCookieJar: Boolean? = true,
    override var jsLib: String? = null,
) : BaseSource {
    @Transient
    internal var runtimeId: Long? = null

    override fun getTag(): String = sourceName
    override fun getSiteUrl(): String = sourceUrl
    override fun getKey(): String = runtimeId?.let { "rss:$it:$sourceUrl" } ?: "rss:$sourceUrl"
}
