package me.rerere.rikkahub.data.ai.net

import me.rerere.search.extract.ScrapeSchema

/**
 * Free-reading round - page readers (web_fetch, web_extract, deep-research fetches) send a
 * browser-shaped User-Agent on purpose: the app-wide default (`RikkaHub-Android/<v>`,
 * applied by the shared client's interceptor) is the first thing anti-bot layers reject
 * while the DDG/Bing/SearXNG scrapers have always hardcoded Chrome. A User-Agent the user
 * explicitly configured in network settings still wins; blank falls back to [DEFAULT].
 */
object ReaderAgent {
    const val DEFAULT: String = ScrapeSchema.DEFAULT_USER_AGENT

    fun resolve(networkSettingUserAgent: String): String =
        networkSettingUserAgent.trim().ifEmpty { DEFAULT }
}
