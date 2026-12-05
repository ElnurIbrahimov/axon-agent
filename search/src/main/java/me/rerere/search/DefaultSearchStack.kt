package me.rerere.search

/**
 * Free-search follow-up - the owner-requested zero-key search stack.
 *
 * Keeps the user's configured services exactly as they are (order preserved, nothing
 * removed), appends the keyless resilient arms when absent, and pins the DuckDuckGo
 * region only when the user has not chosen one. Defaults follow the device locale
 *  instead of a hardcoded region. Pure + idempotent, so the
 * one-time device migration that calls it is fully unit-testable.
 */
fun withFreeSearchStack(
    services: List<SearchServiceOptions>,
    ddgRegion: String = defaultDdgRegion(),
    wikipediaLanguage: String = defaultWikipediaLanguage(),
): List<SearchServiceOptions> {
    val result = services.map { service ->
        if (service is SearchServiceOptions.DuckDuckGoOptions &&
            service.region.isBlank() &&
            ddgRegion.isNotBlank()
        ) {
            service.copy(region = ddgRegion)
        } else {
            service
        }
    }.toMutableList()
    // DDG is the strongest keyless arm; re-add it whenever a list lost it
    // (previously only its region was adjusted, so a stack without DDG stayed degraded).
    if (result.none { it is SearchServiceOptions.DuckDuckGoOptions }) {
        result.add(SearchServiceOptions.DuckDuckGoOptions(region = ddgRegion))
    }
    if (result.none { it is SearchServiceOptions.BingLocalOptions }) {
        result.add(SearchServiceOptions.BingLocalOptions())
    }
    if (result.none { it is SearchServiceOptions.YahooLocalOptions }) {
        result.add(SearchServiceOptions.YahooLocalOptions())
    }
    if (result.none { it is SearchServiceOptions.WikipediaOptions }) {
        result.add(SearchServiceOptions.WikipediaOptions(language = wikipediaLanguage))
    }
    return result
}

/**
 * DDG's `kl` convention is "<region>-<language>"; derive both
 * from the device locale (country code first, falling back to the language) so a fresh
 * install is not pinned to the owner's region.
 */
internal fun defaultDdgRegion(): String {
    val locale = java.util.Locale.getDefault()
    val language = locale.language.takeIf { it.isNotBlank() && it != "und" } ?: "en"
    val region = locale.country.takeIf { it.isNotBlank() }?.lowercase() ?: language
    return "$region-$language"
}

/** Wikipedia language follows the device locale. */
internal fun defaultWikipediaLanguage(): String =
    java.util.Locale.getDefault().language.takeIf { it.isNotBlank() && it != "und" } ?: "en"
