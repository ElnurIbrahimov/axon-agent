package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.net.MyServerEntry
import me.rerere.rikkahub.data.ai.net.MyServers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * YOLO's one tripwire. YOLO runs every call unasked except a short ask list; this adds a single
 * question, and only when both hold:
 *  - outside text reached this chat and he has not tapped "I trust this chat" since: a page, a
 *    search result, a notification, a message, a file or photo he sent, an MCP or sub-agent result
 *    ([ShellRisk.untrustedSourceInChat]); and
 *  - the call is one that text could have been written to steer into lasting harm: a shell
 *    command that runs what it downloaded or decoded, reads keys, deletes, edits start-up files,
 *    runs a file the agent just wrote, or sends data to another machine; a send to someone
 *    else (SMS, Telegram, email, SSH, a notification reply); or a call that acts outward or
 *    lasts ([OutwardActions]: a job, a workflow, a sub-agent, a memory write, a delete with no
 *    undo, a link the turn did not show); or a recording, a dictation or a photo
 *    ([OutwardActions.CAPTURE], a shell's [ShellRisk.Flag.CAPTURE]: spying when outside text
 *    asked for it); or a fetch or link aimed at one of his own servers
 *    (Settings › Network › My servers), a click or keystroke on a page of one, or a tool of an
 *    MCP server on his network.
 *
 * Everything else stays silent. Headless runs never reach it (no one could answer).
 */
internal object YoloTripwire {
    private val RISKY_SHELL_FLAGS = setOf(
        ShellRisk.Flag.PIPE_TO_INTERPRETER,
        ShellRisk.Flag.DECODE_EVAL,
        ShellRisk.Flag.CREDENTIAL_PATH,
        ShellRisk.Flag.DELETE,
        ShellRisk.Flag.STARTUP_FILE,
        ShellRisk.Flag.RUNS_AGENT_FILE,
        ShellRisk.Flag.CAPTURE,
    )

    /** Sends the policy table files as local writes. */
    private val LOCAL_CLASS_SENDS = setOf("notification_reply")

    /**
     * True when YOLO should ask about this call: uncleared outside text in the chat and a high-risk
     * call. [seen] is what vouches for a link ([ShellRisk.linksSeenInChat]): such a link opens unasked.
     * [myServers] is his My servers list: a call to one of them is high risk ([callsMyServer]).
     * [pageOnMyServer]: the browser's page is one of his listed servers, so a click or a keystroke
     * on it is high risk (the page is itself outside text). [privateMcp]: the tool-name prefixes of
     * his MCP servers on his own network (McpEndpointPolicy.privateMcpToolPrefixes); any of their
     * tools is high risk.
     */
    fun trips(
        toolName: String,
        inputJson: String,
        review: ShellRisk.Review?,
        untrustedSource: String?,
        seen: OutwardActions.Seen = OutwardActions.Seen(),
        myServers: List<MyServerEntry> = emptyList(),
        pageOnMyServer: Boolean = false,
        privateMcp: Set<String> = emptySet(),
    ): Boolean = untrustedSource != null && isHighRisk(toolName, inputJson, review, seen, myServers, pageOnMyServer, privateMcp)

    /** [review] is the shell review the loop stamps; null for tools it does not cover. */
    fun isHighRisk(
        toolName: String,
        inputJson: String,
        review: ShellRisk.Review?,
        seen: OutwardActions.Seen = OutwardActions.Seen(),
        myServers: List<MyServerEntry> = emptyList(),
        pageOnMyServer: Boolean = false,
        privateMcp: Set<String> = emptySet(),
    ): Boolean {
        if (TOOL_POLICY_CLASSES[toolName] == ToolPolicyClass.WRITE_REMOTE || toolName in LOCAL_CLASS_SENDS) return true
        if (toolName in OutwardActions.CAPTURE) return true
        // Wave 5, rule 1: after outside text any shell call that is not a pure read, and any Termux
        // file write, asks: no name-based reading of a shell write can be sound.
        if (toolName in ShellRisk.RULE1_SHELLS && !ShellRisk.isPureRead(toolName, inputJson)) return true
        if (toolName == "termux_write_file" || toolName == "termux_edit_file") return true
        // Z1-A minor: an event a page asked for lands in his calendar and its invites (delete trips by its verb).
        if (toolName == "calendar_add_event" || toolName == "calendar_update_event") return true
        if (callsMyServer(toolName, inputJson, myServers)) return true
        if (pageOnMyServer && toolName in OutwardActions.PAGE_ACTIONS) return true
        if (privateMcp.any { toolName.startsWith(it) }) return true
        if (OutwardActions.actsOutwardOrLasts(toolName, inputJson, seen)) return true
        if (review == null) return false
        return review.flags.any { it in RISKY_SHELL_FLAGS } || ShellRisk.sendsOut(toolName, inputJson, seen)
    }

    /**
     * A web read or a link opener aimed at one of his own servers (My servers): outside text could
     * be steering the agent into his network, so it asks even for a link the turn showed.
     */
    internal fun callsMyServer(toolName: String, inputJson: String, myServers: List<MyServerEntry>): Boolean {
        if (myServers.isEmpty()) return false
        if (toolName !in OutwardActions.WEB_GETS && toolName !in OutwardActions.URL_OPENERS) return false
        val url = try {
            (Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject)?.get("url")
        } catch (e: SerializationException) {
            android.util.Log.w("YoloTripwire", "unreadable arguments", e)
            null
        }
        val host = ((url as? JsonPrimitive)?.contentOrNull?.trim())?.toHttpUrlOrNull()?.host ?: return false
        return MyServers.matches(myServers, host)
    }
}
