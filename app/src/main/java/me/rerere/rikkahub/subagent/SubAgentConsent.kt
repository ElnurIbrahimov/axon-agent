package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.room.RoomMention

/**
 * "@Scout find who already sells this": the owner naming his own sub-agent in his own message is
 * his consent to that one dispatch, so it starts without a second card. Modelled on
 * `ownerAskedToRemember`, and as narrow:
 *
 *  - only his latest message counts, typed by him (not a room peer, not an app-made turn, not a
 *    sub-agent's report);
 *  - only names on the calling assistant's own roster count (not the shared library, not
 *    `@everyone`), and every member the call starts must be one he named;
 *  - a call that passes its own `tools` list asks: that is more than he set the agent up for;
 *  - outside text in this chat (a page, an SMS, a report) cancels it until he taps "I trust this
 *    chat" ([ShellRisk.untrustedSourceInChat]): it may have written the call.
 *
 * Everything else is unchanged: the hardline floor, the unattended refusal and the chat-scope-only
 * grant (ToolApprovalDefaults.OWNER_REQUEST_CONSENT records the exemption and why).
 */
internal fun ownerAskedToDelegate(
    toolName: String,
    input: JsonElement,
    messages: List<UIMessage>,
    roster: List<SubAgentProfile>,
): Boolean {
    if (toolName != SUBAGENT_DISPATCH_TOOL || toolName !in ToolApprovalDefaults.OWNER_REQUEST_CONSENT) return false
    val args = input as? JsonObject ?: return false
    if (args["tools"].let { it != null && it !is JsonNull }) return false
    val asked = requestedAgents(args) ?: return false
    if (asked.isEmpty()) return false
    val owner = messages.lastOrNull { it.role == MessageRole.USER } ?: return false
    if (owner.isSynthetic || owner.appOrigin != null) return false
    if (owner.parts.any { it is UIMessagePart.SubAgentResult }) return false
    val text = owner.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val named = mentionedRosterNames(text, roster)
    if (!named.containsAll(asked)) return false
    return ShellRisk.untrustedSourceInChat(messages) == null
}

/**
 * The agent of every member the call would start, lower-cased. Null when any member has no agent
 * (an ad-hoc run nobody named) or the call is unreadable.
 */
internal fun requestedAgents(args: JsonObject): Set<String>? {
    val tasks = args["tasks"]?.takeUnless { it is JsonNull }
    val names = if (tasks != null) {
        val specs = SubAgentTeam.parseTasks(tasks) ?: return null
        specs.map { it.agent ?: return null }
    } else {
        val single = (args["agent"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        listOf(single)
    }
    return names.map { it.lowercase() }.toSet()
}

/** The enabled roster names [text] mentions as `@Name`, lower-cased. `@everyone` names nobody. */
internal fun mentionedRosterNames(text: String, roster: List<SubAgentProfile>): Set<String> {
    val enabled = roster.filter { it.enabled && it.name.isNotBlank() }
    val names = enabled.associate { it.id to it.name.trim() }
    return RoomMention.mentions(text, enabled.map { it.id }, names)
        .filter { !it.everyone }
        .mapNotNull { mention -> mention.member?.let { names[it]?.lowercase() } }
        .toSet()
}
