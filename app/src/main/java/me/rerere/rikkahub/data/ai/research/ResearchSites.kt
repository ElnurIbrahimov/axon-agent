package me.rerere.rikkahub.data.ai.research

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import me.rerere.search.isDomainBlocked

/**
 * R9 - the sites one research run is limited to ("only nature.com and arxiv.org"). It rides on the
 * run's coroutine context, so every search the run makes - its own, its workers', its follow-ups -
 * sees it without each call passing it along.
 */
internal class ResearchSites(val only: List<String>) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ResearchSites>
}

/** Most sites one run can be limited to (each becomes a site: term in every search). */
internal const val MAX_RESEARCH_SITES = 5

/** Most sites one run can leave out. */
internal const val MAX_EXCLUDED_SITES = 10

/** The sites the current run is limited to; empty searches the whole web. */
internal suspend fun researchSites(): List<String> = currentCoroutineContext()[ResearchSites]?.only.orEmpty()

/** User-given sites as bare hosts (a full address like www.nature.com/x becomes nature.com), no repeats, at most [max]. */
internal fun normalizeSites(raw: List<String>, max: Int): List<String> = raw.mapNotNull { site ->
    site.trim().lowercase()
        .removePrefix("https://").removePrefix("http://").removePrefix("www.")
        .substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
        .trim()
        .takeIf { host -> '.' in host && host.all { it.isLetterOrDigit() || it == '.' || it == '-' } }
}.distinct().take(max)

/** [query] limited to [sites] with the site: operator the major engines understand. */
internal fun siteRestricted(query: String, sites: List<String>): String = when (sites.size) {
    0 -> query
    1 -> "$query site:${sites[0]}"
    else -> "$query (" + sites.joinToString(" OR ") { "site:$it" } + ")"
}

/** Whether a page on [domain] may be used: always without a limit, else on one of [sites] or under it. */
internal fun onSites(domain: String, sites: List<String>): Boolean = sites.isEmpty() || isDomainBlocked(domain, sites)
