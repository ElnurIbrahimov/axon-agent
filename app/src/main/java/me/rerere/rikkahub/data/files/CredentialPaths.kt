package me.rerere.rikkahub.data.files

/**
 * The single list of sandbox-relative paths that hold credentials
 * and must never be readable through ANY file surface (the web file route and the agent's
 * file tools). Each surface used to keep its own short list and they drifted: the web
 * route served `web_auth_salt` and would have served `browser-profile/`, and every new
 * credential store silently became readable by whichever surface forgot it.
 *
 * Deliberately NOT denied: workspaces/, skills/, images/, videos/, upload/, fonts/ and
 * tool_outputs/ - the agent's file tools keep working in them. Not being denied here does not
 * make a path public: the web file route serves only its own short allowlist on top of this
 * list (isServedFilesRoutePath in web/routes/FilesRoutes.kt).
 */
object CredentialPaths {

    /** Directory segments (at any depth) that are credential stores. */
    val DENIED_SEGMENTS: Set<String> = setOf(
        // DataStore preference files (raw provider API keys, web password, bot tokens).
        "datastore",
        "no_backup",
        // Insurance in case a future layout places these under filesDir.
        "shared_prefs",
        "databases",
        // Auto-snapshot archives (full Room-DB copies, SSH secrets).
        "backups",
        "browser-profile", // WebView cookies + localStorage
        "mcp", // MCP telemetry (server inventory, call history)
        "cost", // budget-alert state
        "portable-datastore", // Credential snapshots awaiting apply (sealed at rest)
        "exec", // the job ledger: every command run and its full output, from any conversation
    )

    /** Root-level files that carry credentials or device-trust state. */
    val DENIED_FILE_NAMES: Set<String> = setOf(
        "web_auth_salt", // web-auth revocation salt
        "known_hosts", // SSH host-trust file
        "model_metadata.json", // last-good model catalog
    )

    /**
     * True when a sandbox-relative path points at a credential store. Pure string logic
     * so it runs in every unit-test environment (POSIX or Windows).
     */
    fun isDeniedRelativePath(relative: String): Boolean {
        val segments = relative.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.any { it.lowercase() in DENIED_SEGMENTS }) return true
        // WebView cookies, localStorage and its cache. No data-directory suffix is set, so the
        // store is app_webview/ (profiles nest under it), not the browser-profile folder.
        if (segments.first().lowercase().startsWith("app_webview")) return true
        if (segments.first().lowercase() == "cache" && segments.getOrNull(1)?.lowercase() == "webview") return true
        if (segments.any { it.contains(".preferences_pb", ignoreCase = true) }) return true
        val leaf = segments.last().lowercase()
        return leaf in DENIED_FILE_NAMES || leaf.startsWith("skill_secrets")
    }
}
