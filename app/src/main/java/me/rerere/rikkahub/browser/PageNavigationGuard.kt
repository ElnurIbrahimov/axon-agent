package me.rerere.rikkahub.browser

import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral

/** What the user's browser does when a page tries to navigate it to another host. */
internal enum class PageNavigation {
    ALLOW,
    BLOCK,

    /** Cancel, resolve the name off the main thread, and load it only if every address is public. */
    CHECK,
}

private val IPV4_DOTTED = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

/** Suffixes reserved for local networks; none of them is a public name. */
private val LOCAL_ONLY_SUFFIXES = listOf(".localhost", ".local", ".lan", ".home.arpa", ".internal")

/**
 * A page (or a script injected into it) steering the user's browser to [targetHost]. Explicit
 * navigation - the address bar, browser_open - never comes through here.
 *
 * Private literals and local-only names are refused outright: a single-label name ("router",
 * "localhost") is never a public host. Any other name could still resolve to a private address,
 * which needs a lookup the main thread cannot do. Same-host moves stay allowed, so a local page
 * the user opened deliberately keeps working inside itself.
 */
internal fun pageNavigationVerdict(scheme: String?, targetHost: String?, currentHost: String?): PageNavigation {
    if (targetHost == null || targetHost.equals(currentHost, ignoreCase = true)) return PageNavigation.ALLOW
    val host = targetHost.lowercase().trimEnd('.')
    if (hostIsBlockedLiteral(host)) return PageNavigation.BLOCK
    if (IPV4_DOTTED.matches(host) || host.contains(':')) return PageNavigation.ALLOW
    if (!host.contains('.') || LOCAL_ONLY_SUFFIXES.any { host.endsWith(it) }) return PageNavigation.BLOCK
    val web = scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)
    return if (web) PageNavigation.CHECK else PageNavigation.ALLOW
}
