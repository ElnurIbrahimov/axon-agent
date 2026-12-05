package me.rerere.search

/** Ops round - normalize a domain rule or a result host to a comparable form. */
internal fun normalizeDomain(raw: String): String? {
    val cleaned = raw.trim().lowercase()
        .removePrefix("https://").removePrefix("http://")
        .removePrefix("www.")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .substringBefore(':')
        .trim()
    return cleaned.takeIf { it.isNotBlank() && '.' in it }
}

/** True when [host] equals a blocked rule or is a subdomain of it. */
fun isDomainBlocked(host: String, blocked: List<String>): Boolean {
    if (blocked.isEmpty()) return false
    val normalized = normalizeDomain(host) ?: return false
    return blocked.asSequence()
        .mapNotNull(::normalizeDomain)
        .any { rule -> normalized == rule || normalized.endsWith(".$rule") }
}

private fun isDomainBoosted(host: String, boosted: List<String>): Boolean {
    if (boosted.isEmpty()) return false
    val normalized = normalizeDomain(host) ?: return false
    return boosted.asSequence()
        .mapNotNull(::normalizeDomain)
        .any { rule -> normalized == rule || normalized.endsWith(".$rule") }
}

/**
 * Ops round - apply the user's domain rules to a result set: blocked domains (and their
 * subdomains) are dropped; boosted domains keep their relative order but move in front of
 * everything else. An empty rule set is a no-op; unresolvable hosts are never dropped by
 * accident.
 */
fun SearchResult.applyDomainCuration(blocked: List<String>, boosted: List<String>): SearchResult {
    if (blocked.isEmpty() && boosted.isEmpty()) return this
    val kept = items.filter { item -> !isDomainBlocked(item.url, blocked) }
    if (boosted.isEmpty() || kept.size < 2) return copy(items = kept)
    val (preferred, rest) = kept.partition { item -> isDomainBoosted(item.url, boosted) }
    return copy(items = preferred + rest)
}
