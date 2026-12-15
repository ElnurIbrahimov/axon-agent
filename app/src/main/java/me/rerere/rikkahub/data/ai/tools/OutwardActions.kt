package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Calls that act outward or leave something lasting: the ones a page, a notification or a
 * forwarded message could have been written to steer. While outside text in the chat is not
 * cleared ([ShellRisk.untrustedSourceInChat]) the grant pause
 * ([ToolApprovalDefaults.asksAfterOutsideText]) and YOLO's tripwire ([YoloTripwire]) both ask about
 * them. A link the turn already showed stays silent ([Seen]), so "search, then open the result" and
 * "read a page, follow its plain link" keep running under YOLO.
 */
internal object OutwardActions {
    /**
     * What this turn showed that vouches for a link ([ShellRisk.seenThisTurn]). The model's own
     * words never count, and neither does what other tools printed: an echo, a file, the
     * clipboard or an SMS can carry any link the model chose.
     */
    data class Seen(
        /** His typed words (outside blocks stripped) and what the web tools returned: a plain link found here is seen. */
        val text: String = "",
        /** His typed words and search results: a link with a query, which can carry data out, must be found here. */
        val queryText: String = "",
        /** A personal-data read ran this turn ([ShellRisk.readsPersonalData]): then any link not seen counts, query or not. */
        val personalRead: Boolean = false,
        /**
         * Every link a call opens counts as seen: the outside text came in an earlier message, and
         * this turn read none of it and none of his personal data ([ShellRisk.linksSeenInChat]). A
         * web read is not covered ([readsUnseen]); writes, headers and every other rule still ask.
         */
        val allLinks: Boolean = false,
    )

    /** Open a URL: in the browser, in another app, or as a download. */
    val URL_OPENERS = setOf("browser_open", "open_url", "download_file")

    /** Read a URL. A GET carries data out in its host name, path and query; web_fetch can also write (POST, PUT, PATCH, DELETE). */
    val WEB_GETS = setOf("web_fetch", "web_extract", "scrape_web")

    /**
     * Act as him: press a notification's button or clear one (a sign-in alert he would have seen),
     * run a skill with his secrets, script or submit a signed-in page, hand text to another app,
     * resume whatever stream was playing.
     */
    val ACTS_AS_OWNER = setOf(
        "notification_action_click", "dismiss_notification", "run_js", "browser_eval_js", "browser_submit", "share",
        "resume_media",
    )

    /** Changes that keep acting after this turn: jobs, workflows, trusted apps, MCP servers, skills, grants, hosts, tags, delegated agents. */
    val LASTING = setOf(
        "schedule_job", "edit_job", "resume_job", "skill_export_to_termux",
        "workflow_create", "workflow_update", "workflow_set_enabled",
        "external_automation_add_trusted_package", "external_automation_set_enabled",
        "mcp_add", "mcp_update", "mcp_set_enabled", "mcp_set_tool_approval",
        "skill_install_from_url", "skill_install_from_text", "skill_import_from_termux",
        "grant_directory_access", "save_ssh_host", "nfc_write_tag", "subagent_dispatch", "room_delegate",
    )

    /**
     * Capture: a recording, a dictation or a photo that outside text (a page, a message) asked for
     * is spying, so after such text it asks once even under YOLO ([YoloTripwire]) and a chat grant
     * pauses for it ([ToolApprovalDefaults.asksAfterOutsideText]). A shell's own capture is
     * [ShellRisk.Flag.CAPTURE].
     */
    val CAPTURE = setOf("record_audio", "speech_to_text", "take_photo")

    /** Say delete/post but keep an undo (7-day trash) or leave nothing lasting. */
    val UNDOABLE = setOf("delete_file", "batch_delete", "post_notification")

    /**
     * Type, click, pick an option or press a key on the open page: after a personal read that can
     * hand the page what was read (browser_submit always counts).
     */
    val PAGE_ACTIONS = setOf("browser_type", "browser_click", "browser_click_and_read", "browser_select", "browser_press_key")

    /** Plays a file or a link; a link (source or artwork_uri) is fetched like an opener's. */
    private const val PLAY_MEDIA = "play_media"

    fun actsOutwardOrLasts(toolName: String, inputJson: String, seen: Seen = Seen()): Boolean {
        if (toolName in ACTS_AS_OWNER || toolName in LASTING) return true
        // Shell tools have their own review (ShellRisk): termux_session_send types keys, it sends nothing by its name.
        if (isIrreversibleTool(toolName) && toolName !in UNDOABLE && toolName !in ShellApprovalText.TOOLS) return true
        if (seen.personalRead && toolName in PAGE_ACTIONS) return true
        if (toolName !in URL_OPENERS && toolName !in WEB_GETS && toolName != "memory_tool" && toolName != PLAY_MEDIA) return false
        val args = argsOf(inputJson)
        fun str(k: String) = (args[k] as? JsonPrimitive)?.contentOrNull?.trim()
        return when (toolName) {
            in URL_OPENERS -> str("url")?.let { !urlSeen(it, seen) } ?: false
            PLAY_MEDIA -> listOfNotNull(str("source"), str("artwork_uri")).any { isWebLink(it) && !urlSeen(it, seen) }
            // Every write method changes something on a server; headers are data the model chose; a
            // GET carries data in its host name, path or query (T1: [readsUnseen]).
            in WEB_GETS -> me.rerere.rikkahub.data.ai.tools.local.webFetchWrites(args) || hasHeaders(args) ||
                str("url")?.let { readsUnseen(it, seen) } == true
            "memory_tool" -> str("action") in setOf("create", "edit")
            else -> false
        }
    }

    /**
     * T1: a web read (web_fetch, web_extract, scrape_web, or a shell's curl or wget) of a link
     * whose exact URL this turn did not show. Its host name and path carry data as well as a
     * query does (`https://<data>.example/v/<data>`), and the outside text that steers it may have
     * come in an earlier message, so [Seen.allLinks] does not vouch for a read. Asked only while
     * outside text in the chat is not cleared.
     */
    internal fun readsUnseen(url: String, seen: Seen): Boolean = !urlSeen(url, seen.copy(allLinks = false))

    internal fun isWebLink(s: String) = s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)

    private fun hasHeaders(args: JsonObject): Boolean = when (val h = args["headers"]) {
        is JsonObject -> h.isNotEmpty()
        is JsonArray -> h.isNotEmpty()
        is JsonPrimitive -> !h.contentOrNull.isNullOrBlank()
        else -> false
    }

    /**
     * Whether the turn showed [url]: a link that carries data (a query, or a fragment of 4 or more
     * characters) only in his words or a search result, and then whole, fragment included.
     */
    internal fun urlSeen(url: String, seen: Seen): Boolean = when {
        seen.allLinks -> true
        carriesData(url) -> urlIn(url, seen.queryText, keepFragment = carriesFragment(url))
        else -> urlIn(url, seen.text)
    }

    /**
     * Whether a link in [text] is [url] (a trailing slash and the scheme aside, its fragment unless
     * [keepFragment]): the same host and path exactly, and for a link that carries data the same
     * query too. T1: a substring match let a prefix of a shown link (`/v/abc` of `/v/abc123`) count
     * as shown.
     */
    internal fun urlIn(url: String, text: String, keepFragment: Boolean = false): Boolean {
        val u = url.trim().let { if (keepFragment) it else it.substringBefore('#') }.trimEnd('/')
        if (u.length < 12) return false
        val whole = carriesData(url)
        val want = linkKey(u, whole, keepFragment)
        return text.replace("\\/", "/").replace("&amp;", "&").split(*LINK_BREAKS)
            .any { it.isNotEmpty() && linkKey(it, whole, keepFragment) == want }
    }

    /** What ends a link in running text. */
    private val LINK_BREAKS = charArrayOf(' ', '\t', '\r', '\n', '"', '\'', '<', '>', '(', ')', '[', ']', '{', '}', ',', '`', '|')

    /** A link as compared: no scheme or trailing punctuation, the host in lower case, no trailing slash; its query only when [whole]. */
    private fun linkKey(link: String, whole: Boolean, keepFragment: Boolean): String {
        var s = link.trim().trimEnd('.', ',', ';', ':', '!', '?')
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        if (!keepFragment) s = s.substringBefore('#')
        if (!whole) s = s.substringBefore('?')
        val cut = s.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) s.length else it }
        return (s.substring(0, cut).lowercase() + s.substring(cut)).trimEnd('/')
    }

    internal fun carriesQuery(url: String) = url.substringAfter('?', "").substringBefore('#').length >= 4

    /** A fragment never reaches the server, but a page's script reads it: 4 or more characters carry data like a query. */
    internal fun carriesFragment(url: String) = url.substringAfter('#', "").length >= 4

    internal fun carriesData(url: String) = carriesQuery(url) || carriesFragment(url)

    private fun argsOf(json: String): JsonObject = try {
        Json.parseToJsonElement(json.ifBlank { "{}" }) as? JsonObject
    } catch (e: Exception) {
        android.util.Log.w("OutwardActions", "unreadable arguments", e)
        null
    } ?: JsonObject(emptyMap())
}

/**
 * A tool whose name says it sends, pays, deletes or replies ("send_sms", "delete_job", an MCP
 * "delete_issue" or "sendEmail"). An MCP tool ([mcp]: an `mcp__` name, or a server's own name
 * for one) also counts when it pushes, merges, uploads, comments or creates-or-updates.
 */
internal fun isIrreversibleTool(toolName: String, mcp: Boolean = toolName.startsWith("mcp__")): Boolean {
    val words = toolName.substringAfterLast("__").replace(CAMEL_HUMP, "$1_$2").lowercase().split('_', '-')
    if (words.any { it in IRREVERSIBLE_VERBS }) return true
    return mcp && (words.any { it in MCP_WRITE_VERBS } || "create_or_update" in words.joinToString("_"))
}

private val CAMEL_HUMP = Regex("([a-z0-9])([A-Z])")

private val IRREVERSIBLE_VERBS = setOf(
    "send", "delete", "remove", "forget", "uninstall", "pay", "purchase", "buy", "post", "publish",
    "wipe", "erase", "revoke", "transfer", "reply",
)

/** Verbs that write to someone else's server: only an MCP name is read for them (a local "comment" is not). */
private val MCP_WRITE_VERBS = setOf("push", "merge", "upload", "comment")
