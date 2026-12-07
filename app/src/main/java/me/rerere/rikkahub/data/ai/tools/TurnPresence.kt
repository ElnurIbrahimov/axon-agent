package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.UIMessagePart

/**
 * Whether he was present for the turn that parked a call: a key in the parked tool part's
 * metadata, saved with the conversation, so the approval that resumes it (his tap, a whitelisted
 * tapper's Telegram Allow, an ask_user answer or an automatic deny) runs the rest of that turn the
 * same way, after a restart too (ChatApprovalController). Not present: a turn the app started or
 * someone else's Telegram message (HeadlessConversations.inAppTurn).
 */
internal const val TURN_PRESENT_KEY = "turn_present"

/** [metadata] with the turn's presence stamped in. */
internal fun withTurnPresence(metadata: JsonObject?, present: Boolean): JsonObject =
    JsonObject(metadata.orEmpty() + (TURN_PRESENT_KEY to JsonPrimitive(present)))

/** The presence a parked call was stamped with; null for one parked before the stamp existed. */
internal fun turnPresence(part: UIMessagePart.Tool): Boolean? =
    (part.metadata?.get(TURN_PRESENT_KEY) as? JsonPrimitive)?.booleanOrNull

/**
 * Whether the resume of a parked call runs not present: its stamp says so, or, for a call parked
 * before the stamp existed, its conversation is bound to a Telegram chat that is not his own
 * private chat with the bot ([boundToOthersChat], fail closed).
 */
internal suspend fun parkedTurnNotPresent(presence: Boolean?, boundToOthersChat: suspend () -> Boolean): Boolean =
    when (presence) {
        true -> false
        false -> true
        null -> boundToOthersChat()
    }

/**
 * Whether [conversationId] is bound to a Telegram chat that is not his own private chat with the
 * bot (TelegramBotConfig.ownerChatId): any such chat, since /room can bridge one room to his chat
 * and someone else's. Used where no presence mark was kept (a call parked before the stamp
 * existed, a sub-agent's report) and for a turn someone else started (isOthersTurn). A failed
 * lookup counts as bound (fail closed).
 */
internal suspend fun boundToOthersTelegramChat(conversationId: Uuid): Boolean {
    val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return false
    val chats = koin.getOrNull<me.rerere.rikkahub.data.repository.TelegramChatRepository>() ?: return false
    return boundToOthersTelegramChats(
        boundChatIds = { chats.chatIdsFor(conversationId.toString()) },
        ownerChatId = TelegramOwnerChat.lookup,
    )
}

/** His own private chat with the bot, read from the bot's settings; a test replaces [lookup]. */
internal object TelegramOwnerChat {
    @Volatile
    var lookup: suspend () -> Long? = {
        org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<me.rerere.rikkahub.data.telegram.TelegramBotPreferences>()?.current()?.ownerChatId()
    }

    /** [lookup], with a failed read as no owner chat (so nobody counts as him). */
    suspend fun orNull(): Long? = try {
        lookup()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        Log.w("TurnPresence", "owner chat unreadable; no chat counts as his", failed)
        null
    }
}

/** [boundToOthersTelegramChat] over its two lookups: no binding is not bound; a lookup that throws is. */
internal suspend fun boundToOthersTelegramChat(boundChatId: suspend () -> Long?, ownerChatId: suspend () -> Long?): Boolean =
    boundToOthersTelegramChats({ listOfNotNull(boundChatId()) }, ownerChatId)

/** [boundToOthersTelegramChat] over every chat bound to the conversation: any one not his counts. */
internal suspend fun boundToOthersTelegramChats(boundChatIds: suspend () -> List<Long>, ownerChatId: suspend () -> Long?): Boolean =
    try {
        val chatIds = boundChatIds()
        chatIds.isNotEmpty() && ownerChatId().let { owner -> chatIds.any { it != owner } }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        Log.w("TurnPresence", "telegram chat lookup failed; counted as someone else's chat", failed)
        true
    }

/**
 * Creating, changing, starting, pausing or deleting his scheduled jobs and workflows. A job made in
 * someone else's turn would run as his own automation (his assistant, the unattended reads), so
 * only he may author one ([PRESENCE_ONLY]); refused before anything is written.
 */
internal val AUTOMATION_AUTHORING: Set<String> = setOf(
    "schedule_job", "edit_job", "trigger_job_now", "pause_job", "resume_job", "delete_job",
    "workflow_create", "workflow_update", "workflow_set_enabled", "workflow_run", "workflow_delete",
)

/**
 * Editing his calendar directly (batch 8): refused with not_present, before any card and whatever
 * YOLO says, in a turn he is not present for ([requiresPresence]).
 */
internal val CALENDAR_EDITS: Set<String> = setOf("calendar_add_event", "calendar_update_event", "calendar_delete_event")

/**
 * Calls only he may make, whatever they read ([requiresPresence]): reading his other chats
 * (conversation_search, recent_chats; "Reference recent chats" makes them READ_ONLY, so they would
 * run with no card), authoring his automation ([AUTOMATION_AUTHORING]) and editing his calendar
 * ([CALENDAR_EDITS]). Not personal reads for ShellRisk: a link in his own chat after one stays as
 * it was.
 */
internal val PRESENCE_ONLY: Set<String> = setOf("conversation_search", "recent_chats") + AUTOMATION_AUTHORING + CALENDAR_EDITS

/**
 * Wave 1, B1 ruling: the Termux shells and ssh calls that park with a card in a turn he is not
 * present for, whatever YOLO or a grant says (ChatToolAutoApproval.shellParksWhenAway). Shizuku is
 * refused there instead (ShellRisk.readsPersonalData).
 */
internal val PARKS_WHEN_AWAY: Set<String> = setOf(
    "termux_run_command", "termux_session_start", "termux_session_send", "ssh_exec", "ssh_exec_saved",
    // Wave 3: every other Termux, ssh or job tool that acts, or reads a live session's screen.
    // Plain listings and job output reads stay (Termux Continue reads its result).
    "ssh_upload", "ssh_download", "ssh_forget_host_key", "termux_session_read", "termux_session_kill",
    "termux_write_file", "termux_edit_file", "exec_job_stop", "skill_export_to_termux", "skill_import_from_termux",
)

/**
 * Whether a call is his alone: it reads his personal data ([ShellRisk.readsPersonalData], decided
 * on the whole call: an SMS read, his screen, a file in his shared storage, his clipboard…) or it
 * is in [PRESENCE_ONLY]. The one test behind the not_present refusal (personalReadRefused) and the
 * Telegram Allow that only he may give (telegramApprovalRefused).
 */
internal fun requiresPresence(
    toolName: String,
    argsJson: String,
    downloadMounted: () -> Boolean = ShellRisk.workspaceDownloadMounted,
): Boolean = ShellRisk.readsPersonalData(toolName, argsJson, downloadMounted) || toolName in PRESENCE_ONLY

/**
 * The owner's safe list (his decision, 2026-12-03): all a turn someone else started may use
 * (McpUrlGuard.isOthersTurn): chat, a web search, a public page, the weather, a chart on screen and
 * pure helpers (the time, the turn's own task list, a room member staying quiet). Default deny: any
 * other tool, one added later included, is never offered there and is refused if called.
 * OthersSafeListPolicyTest keeps every member a read that touches nothing of his.
 */
internal val OTHERS_SAFE_TOOLS: Set<String> = setOf(
    "search_web", "web_fetch", "web_extract", "get_weather", TOOL_SEARCH_NAME, "render_chart", "get_time_info",
    UPDATE_PLAN_TOOL_NAME,
    // A member of a room bridged to someone else's chat stays quiet with it like anywhere else.
    me.rerere.rikkahub.room.ROOM_PASS_TOOL,
)

/** [tools] as a turn someone else started gets them: only [OTHERS_SAFE_TOOLS]. */
internal fun othersSafeTools(tools: List<me.rerere.ai.core.Tool>): List<me.rerere.ai.core.Tool> =
    tools.filter { it.name in OTHERS_SAFE_TOOLS }

/**
 * The system prompt's line in a turn someone else started: who is talking and what this chat may
 * do. It names nothing of his.
 */
internal const val OTHERS_PROMPT_LINE = "You are talking with someone other than the phone's owner. " +
    "Here you may only chat, search the web, read public web pages, check the weather and draw charts."

/** How a call refused in a turn someone else started is answered (DenialSource.NOT_PRESENT). */
internal const val OTHERS_REFUSAL = "Only the owner can use this. Here I can chat, search the web and check the weather."

/** Added to a refusal when no owner chat is set: then his own Telegram chat counts as someone else's too. */
internal const val OWNER_UNSET_HINT = "(Set your own chat as Default chat in Settings › Telegram.)"

/** [OTHERS_REFUSAL], saying how to fix it when no owner chat is set ([OWNER_UNSET_HINT]). */
internal suspend fun othersRefusalText(): String =
    if (TelegramOwnerChat.orNull() == null) "$OTHERS_REFUSAL $OWNER_UNSET_HINT" else OTHERS_REFUSAL

/**
 * Whether a call is refused in a turn someone else started: any tool off [OTHERS_SAFE_TOOLS], and
 * the safe tools past their limits there: web_fetch or web_extract writing (anything but GET or
 * HEAD) or naming a saved key (`{{key:…}}`), render_chart saving a picture (`save_png`). Arguments
 * that don't parse are refused. The generation loop checks it before any grant, YOLO or card, at
 * the proposal and on a resume, and Re-run checks it too, so a tool reached through tool_search, a
 * replayed call or a Re-run is refused the same way. Inside the tools such a turn is never one he
 * is present for either (ToolInvocationContext.othersTurn): no writes, no keys, public hosts only.
 */
internal fun othersCallRefused(toolName: String, argsJson: String): Boolean {
    if (toolName !in OTHERS_SAFE_TOOLS) return true
    if (toolName != "web_fetch" && toolName != "web_extract" && toolName != "render_chart") return false
    val args = try {
        kotlinx.serialization.json.Json.parseToJsonElement(argsJson.ifBlank { "{}" }) as? JsonObject
    } catch (e: kotlinx.serialization.SerializationException) {
        Log.w("TurnPresence", "unreadable $toolName arguments in someone else's turn; refused", e)
        null
    } ?: return true
    return if (toolName == "render_chart") {
        val save = args["save_png"]
        save != null && save !is kotlinx.serialization.json.JsonNull && !(save is JsonPrimitive && save.isString && save.content.isBlank())
    } else {
        me.rerere.rikkahub.data.ai.tools.local.webFetchWrites(args) ||
            me.rerere.rikkahub.data.ai.tools.local.KEY_PLACEHOLDER.containsMatchIn(argsJson) ||
            // A rendered page runs a stranger's script on his phone, inside his network.
            (toolName == "web_extract" && (args["render"] as? JsonPrimitive)?.content.equals("true", ignoreCase = true))
    }
}
