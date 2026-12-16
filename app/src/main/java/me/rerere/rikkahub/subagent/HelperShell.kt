package me.rerere.rikkahub.subagent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.OutwardActions
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolCallScope
import kotlin.uuid.Uuid

/**
 * RT-T (owner decision, 2026-12-15): a helper's Termux is "pre-approved only".
 *
 * A helper (a sub-agent child) runs unattended, where no shell ever ran. It may now run
 * `termux_run_command`, in shell-line mode only (`command`, optionally `timeout_seconds`), when the
 * owner's own grants already cover that command: the dispatching chat's "Allow for this task" on
 * the tool or "Allow <host> for this task", or a stored Always grant (which a shell tool never has:
 * CHAT_SCOPE_ONLY). The decision is the main chat's own ([me.rerere.rikkahub.service.shouldAutoApproveTool],
 * [ToolApprovalDefaults.grantPaused], [ToolApprovalDefaults.hostGrantCovers]), over the dispatching
 * chat's messages and the helper's own (outside text in either pauses a grant), with YOLO left out:
 * YOLO is not a grant. It is read live at each call and never keeps his grant alive, so a helper's
 * shell ends with his task like his own.
 *
 * Every other command is refused before it runs with [REFUSAL], a line the lead can relay: no card,
 * no notification. The safety floor (HardlineCommandGuard) still denies first, in the generation
 * loop; the outward rules (risk flags, outside text, client-config and start-up writes) are part of
 * the decision here. No other Termux tool reaches a helper.
 */
internal object HelperShell {

    const val TOOL = "termux_run_command"

    const val REFUSAL = "Not run: this command would need your approval, and helpers can't ask. Ask the lead to run it in the chat."

    /** What the tool's description says to a helper. */
    const val DESCRIPTION_NOTE =
        "As a helper you can run only commands the owner already allowed in the chat that started you; any other command is not run."

    /** The call's keys a covered call may carry: shell-line mode only (HostGrantGrammar's rule). */
    private val SHELL_LINE_KEYS = setOf("command", "timeout_seconds")

    /** A covered call, and the host when "Allow <host> for this task" covered it (it then runs clean). */
    data class Covered(val host: String?)

    /** The chat whose grants [conversationId]'s shell commands may use, when it is a helper armed with one. */
    fun shellFrom(conversationId: Uuid): Uuid? = SubAgentChildren.entry(conversationId)?.shellFrom

    /** [toolName] is the helper's shell in [conversationId]: what the unattended filters let through. */
    fun offered(conversationId: Uuid, toolName: String): Boolean = toolName == TOOL && shellFrom(conversationId) != null

    /**
     * At dispatch: [parent] holds a grant that could cover a helper's command now (a live chat grant
     * on the tool, a live unpaused host grant, or a stored Always grant the main chat would honour).
     * None: the helper gets no shell at all.
     */
    fun grantExists(parent: Uuid, alwaysGranted: Boolean): Boolean =
        ToolApprovalAllowList.liveForChat(parent, TOOL) ||
            ToolApprovalAllowList.liveHostGrants(parent).isNotEmpty() ||
            me.rerere.rikkahub.service.shouldAutoApproveTool(
                toolName = TOOL,
                yolo = false,
                headless = false,
                allowListedForChat = false,
                alwaysAllowed = alwaysGranted,
                isWorkspaceTool = false,
            )

    /** The command of a shell-line call, or null for anything else (executable mode, a working dir, background). */
    fun shellLine(inputJson: String): String? {
        val obj = try {
            Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject
        } catch (e: Exception) {
            android.util.Log.w("HelperShell", "unreadable $TOOL arguments; not run", e)
            null
        } ?: return null
        if (!SHELL_LINE_KEYS.containsAll(obj.keys)) return null
        return (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /**
     * Whether the generation loop would ask for this call ([inputJson] in a chat holding
     * [messages]) whatever any grant says: a write of curl's, wget's or ssh's config, or of a
     * start-up file (GenerationLoop's `cleared`). A helper cannot ask, so such a call is denied
     * before it can park (ChatToolAutoApproval keeps the unattended block for it).
     */
    fun loopWouldAsk(inputJson: String, messages: List<UIMessage>): Boolean {
        val call = UIMessagePart.Tool(toolCallId = "helper-shell", toolName = TOOL, input = inputJson)
        if (ShellRisk.writesClientConfig(TOOL, inputJson, ShellRisk.inClientConfigFolder(call, messages))) return true
        return TOOL in ShellRisk.STARTUP_WRITERS && ShellRisk.reviewFor(call, messages)?.flags?.contains(ShellRisk.Flag.STARTUP_FILE) == true
    }

    /**
     * Whether a helper armed with [parent]'s grants may run [inputJson] now, and how; null = not run.
     * [parentMessages] is the dispatching chat (null when it could not be read: nothing runs, since
     * its outside text would be missed), [childMessages] the helper's own; [alwaysGranted] is his
     * stored Always grant on the tool.
     */
    fun covers(
        inputJson: String,
        parent: Uuid,
        parentMessages: List<UIMessage>?,
        childMessages: List<UIMessage>,
        alwaysGranted: Boolean,
    ): Covered? {
        if (parentMessages == null) return null
        shellLine(inputJson) ?: return null
        // The loop denies these before anything runs; refused here too, whatever any grant says.
        if (HardlineCommandGuard.checkTool(TOOL, inputJson) != null) return null
        val messages = parentMessages + childMessages
        val call = UIMessagePart.Tool(toolCallId = "helper-shell", toolName = TOOL, input = inputJson)
        val review = ShellRisk.reviewFor(call, messages)
        // Writes to curl's, wget's or ssh's config, or a start-up file, ask even under YOLO: no grant covers them.
        if (loopWouldAsk(inputJson, messages)) return null
        val untrusted = ShellRisk.untrustedSourceInChat(messages)
        val seen = if (untrusted != null) ShellRisk.linksSeenInChat(messages) else OutwardActions.Seen()
        val outsideText = untrusted != null && ToolApprovalDefaults.asksAfterOutsideText(TOOL, inputJson, seen)
        val hostCovered = ToolApprovalDefaults.hostGrantCovers(
            TOOL,
            inputJson,
            review?.flags,
            grant = { host -> ToolApprovalAllowList.hostGrant(parent, host) },
            // His grant's life is read from his chat as the main chat reads it; outside text in the
            // helper's own chat (but that host's own reads) pauses it for the helper only. His grant
            // is never paused or kept alive from here.
            pausedSince = { host, origin ->
                ShellRisk.hostGrantPausedSince(parentMessages, origin, host) ||
                    ShellRisk.untrustedSourceInChat(childMessages, ignore = { ownRead(it, host) }) != null
            },
            pause = { },
            personalReadThisTurn = { ShellRisk.personalReadThisTurn(messages) },
        )
        if (hostCovered) return Covered(ShellRisk.hostGrantTarget(TOOL, inputJson))
        // YOLO's tripwire needs outside text, and outside text already suspends every shell grant
        // (Review.suspendsGrant), so it adds nothing here.
        val paused = ToolApprovalDefaults.grantPaused(TOOL, inputJson, review?.suspendsGrant == true, outsideText, tripwire = false)
        val granted = me.rerere.rikkahub.service.shouldAutoApproveTool(
            toolName = TOOL,
            yolo = false,
            headless = false,
            allowListedForChat = !paused && ToolApprovalAllowList.liveForChat(parent, TOOL),
            alwaysAllowed = !paused && alwaysGranted,
            isWorkspaceTool = false,
        )
        return if (granted) Covered(host = null) else null
    }

    /** A read of [host] by the grammar's own command (it does not pause that host's grant). */
    private fun ownRead(tool: UIMessagePart.Tool, host: String): Boolean =
        tool.toolName == TOOL && ShellRisk.hostGrantTarget(tool.toolName, tool.input) == host

    /**
     * [tools] as a helper armed with a shell gets them: [TOOL] runs only what [decide] covers (else
     * [REFUSAL], nothing run) and says so in its description; no other Termux tool is offered. A
     * chat that is no such helper gets [tools] unchanged.
     */
    fun guard(conversationId: Uuid, tools: List<Tool>, decide: suspend (inputJson: String) -> Covered?): List<Tool> {
        if (shellFrom(conversationId) == null) return tools
        return tools.mapNotNull { tool ->
            when {
                tool.name == TOOL -> guarded(tool, decide)
                tool.name.startsWith("termux_") -> null
                else -> tool
            }
        }
    }

    private fun guarded(real: Tool, decide: suspend (inputJson: String) -> Covered?): Tool = real.copy(
        description = real.description + "\n\n" + DESCRIPTION_NOTE,
        execute = { args ->
            val covered = decide(args.toString())
            when {
                covered == null -> listOf(UIMessagePart.Text(REFUSAL))
                // His host grant covered it: it runs clean, as his own covered read does (TermuxTool hostGrantInvocation).
                covered.host != null -> {
                    val scope = currentCoroutineContext()[ToolCallScope]
                    withContext(
                        ToolCallScope(
                            toolCallId = scope?.toolCallId ?: "helper-shell",
                            envelopeEndsAtElapsedMs = scope?.envelopeEndsAtElapsedMs,
                            hostGrant = covered.host,
                        ),
                    ) { real.execute(args) }
                }
                else -> real.execute(args)
            }
        },
    )
}
