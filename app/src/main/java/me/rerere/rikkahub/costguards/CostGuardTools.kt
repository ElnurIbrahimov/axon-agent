package me.rerere.rikkahub.costguards

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

/**
 * Phase 15 — Cost & loop guards, v1 surface.
 *
 * One LLM tool: [checkTokenUsageTool]. Returns the running token totals for a given
 * conversation (defaults to the assistant's current chat) plus the assistant's soft /
 * hard token caps and a simple budget classification (UNDER_SOFT / WARN / OVER_HARD /
 * NO_BUDGET). The model is expected to self-throttle on WARN and stop on OVER_HARD.
 *
 * The GenerationHandler-side auto-stop is now SHIPPED: the
 * generation loop force-ends the turn when the conversation sits at/over its hard cap
 * (stop marker "token_budget"). The tool remains the self-throttle surface for the model.
 *
 * Stuck-detection on screen-automation flows (the second half of Phase 15 per spec) is
 * its own Phase 15.7 — touches the screen-automation pipeline deeply and shipping a
 * partial version risks breaking the existing tap/swipe/scroll loop. Documented in
 * status.md.
 */

private fun errEnv(error: String, detail: String): List<UIMessagePart> {
    val obj = buildJsonObject {
        put("error", error)
        put("detail", detail)
    }
    return listOf(UIMessagePart.Text(obj.toString()))
}

/** The chat check_token_usage reads: the one asked for, else the caller's own; null when neither exists. */
internal fun tokenUsageConversationId(requested: Uuid?, caller: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): Uuid? =
    requested ?: caller.callerConversationId?.let { id -> try { Uuid.parse(id) } catch (_: IllegalArgumentException) { null } }

/**
 * Why [conversation] may not be read by [caller], or null when it may. The caller's own chat is
 * always fine; another one must belong to the caller's assistant and not be incognito. The tool
 * used to read any id it was given, and with none the app's most recent chat.
 */
internal fun tokenUsageRefusal(conversation: me.rerere.rikkahub.data.model.Conversation, caller: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): String? = when {
    conversation.id.toString() == caller.callerConversationId -> null
    conversation.isEphemeral -> "incognito_conversation"
    caller.callerAssistantId != null && conversation.assistantId.toString() != caller.callerAssistantId -> "not_your_conversation"
    else -> null
}

fun checkTokenUsageTool(
    settingsStore: SettingsStore,
    conversationRepo: ConversationRepository,
    invocationContext: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
): Tool = Tool(
    name = "check_token_usage",
    description = """
        Read the running input + output token totals for a conversation and compare them
        against the assistant's soft / hard token-budget caps. Use to self-throttle on a
        long-running task: WARN means slow down or wrap up; OVER_HARD means stop and ask
        the user before continuing. Returns NO_BUDGET when no caps are configured (the
        defaults). If conversation_id is omitted, reports against the current chat; another
        chat must belong to this assistant. Read-only.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("conversation_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Conversation UUID of one of this assistant's chats; omit to use the current chat.")
                })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val rawConvId = params["conversation_id"]?.jsonPrimitive?.contentOrNull
        val settings = settingsStore.settingsFlowRaw.first()
        val requested = rawConvId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val conv = tokenUsageConversationId(requested, invocationContext)
            ?.let { conversationRepo.getConversationById(it) }
            ?: return@Tool errEnv(
                "no_conversation",
                "no conversation found to compute token usage against"
            )
        tokenUsageRefusal(conv, invocationContext)?.let { reason ->
            return@Tool errEnv(reason, "token usage can be read only for this assistant's own chats")
        }
        // Resolve the caps from the CONVERSATION's own assistant: the
        // settings "current" assistant can differ from the caller (delegated runs, Telegram,
        // a background conversation), and reporting the wrong caps self-throttles the wrong
        // budget.
        val assistant = settings.assistants.find { it.id == conv.assistantId }
            ?: settings.getCurrentAssistant()
        val snapshot = TokenBudgetTracker.snapshot(
            conversation = conv,
            softCap = assistant.tokenBudgetSoftCap,
            hardCap = assistant.tokenBudgetHardCap,
        )
        val payload = buildJsonObject {
            put("conversation_id", conv.id.toString())
            put("input_tokens", snapshot.totals.inputTokens)
            put("output_tokens", snapshot.totals.outputTokens)
            put("total_tokens", snapshot.totals.totalTokens)
            put("per_message_max", snapshot.totals.perMessageMax)
            put("message_count", snapshot.totals.messageCount)
            if (snapshot.softCap != null) put("soft_cap", snapshot.softCap)
            if (snapshot.hardCap != null) put("hard_cap", snapshot.hardCap)
            put("status", snapshot.status.name)
            // Paid media calls ride outside token counts;
            // surface the session ledger so the model can see them next to the tokens.
            val media = me.rerere.rikkahub.data.ai.media.MediaSpendLedger.snapshot(conv.id.toString())
            if (media.isNotEmpty()) {
                put("media_calls", buildJsonObject { media.forEach { (kind, n) -> put(kind, n) } })
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
