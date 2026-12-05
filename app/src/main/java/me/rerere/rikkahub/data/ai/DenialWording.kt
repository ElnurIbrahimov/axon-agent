package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState

/**
 * What the model reads for a tool call that did not run. Every denial used to say "denied by
 * user" - a cut-off reply, a safety-floor block and a crashed generation included - so models
 * apologised for refusals the owner never made and abandoned calls they should have re-issued.
 *
 * The owner's own denial keeps its exact wording: changing it would change how models react
 * to a real refusal. Stored outputs are never rewritten; this applies to new denials only.
 */
internal fun deniedToolEnvelope(denied: ToolApprovalState.Denied): String {
    val reason = denied.reason
    if (denied.source == DenialSource.USER) {
        return buildJsonObject {
            put("error", "Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
        }.toString()
    }
    val (code, recovery) = when (denied.source) {
        DenialSource.SAFETY_FLOOR -> "blocked_by_safety_floor" to
            "This never runs through the agent. Do not retry it or a variant of it; tell the user if they need it."
        DenialSource.UNATTENDED -> "needs_live_approval" to
            "Nobody can approve it in this run. Skip it and report that it needs a chat where the user can approve."
        DenialSource.INTERRUPTED -> "interrupted_unknown_outcome" to
            "It may or may not have taken effect. Check the target state before retrying."
        DenialSource.GENERATION_FAILED -> "not_executed" to
            "The request failed while this call was being written, so it never ran. Re-issue it if it is still needed."
        DenialSource.TRUNCATED -> "not_executed_reply_cut_off" to
            "The reply hit the token limit before this call was complete. Re-issue it smaller; split long content across several calls."
        DenialSource.TURN_ENDED -> "not_executed_turn_ended" to
            "The turn ended before this call could run. Do not call tools now."
        DenialSource.NOT_PRESENT -> "not_present" to if (reason.startsWith(me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL)) {
            // Someone else's chat: no list of what is his, only what this chat may do.
            "Do not retry it or any other tool here; chat, search the web, read public pages or check the weather instead, or say you can't do that here."
        } else {
            "Do not retry it or any other read of his messages, mail, notifications, contacts or calls in this chat; say you can't do that here."
        }
        DenialSource.USER -> error("handled above")
    }
    return buildJsonObject {
        put("error", code)
        put("detail", reason)
        put("recovery", recovery)
    }.toString()
}
