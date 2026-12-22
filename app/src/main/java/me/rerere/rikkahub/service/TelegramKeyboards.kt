package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/**
 * Inline-keyboard primitives for the Telegram bot — tool-approval cards, the two-step
 * /model picker, and the registries that map UUIDs to short callback_data tokens (since
 * Telegram caps callback_data at 64 bytes).
 *
 * Lifecycle: every function here is pure (no service state). The state-bearing pieces —
 * sendApprovalPrompt, handleProviderPickCallback, handleModelPickCallback — remain on
 * TelegramBotService because they mutate settings, edit messages, and coordinate with
 * the chat service.
 */

/** Inline-keyboard callback_data prefix and per-scope discriminators for tool-
 *  approval prompts. Telegram caps callback_data at 64 bytes; "apv:N:<uuid>" is
 *  4 + 36 = 40 bytes, comfortably under. */
const val APPROVAL_CB_PREFIX: String = "apv:"
const val APPROVAL_CB_ONCE: String = "1"
const val APPROVAL_CB_CHAT: String = "2"
const val APPROVAL_CB_ALWAYS: String = "3"
const val APPROVAL_CB_DENY: String = "4"
/** Allow this call once and trust the chat ("I trust this chat"): outside text read so far stops making risky actions ask. */
const val APPROVAL_CB_TRUST: String = "5"

/** Inline-keyboard prefix for an interactive ask_user (clarify) question. callback_data is
 *  "clr:<qIdx>:<sel>:<toolCallId>" where sel is an option index or "o" (type your own answer).
 *  toolCallId carries no colons (toolu_… form), so a limit-3 split after the prefix is safe. */
const val CLARIFY_CB_PREFIX: String = "clr:"

/** Inline-keyboard prefix for /model interactive picker. callback_data is
 *  "mdl:<short-token>" where the token is a numeric handle into ModelPickRegistry —
 *  some provider model_ids are too long to fit Telegram's 64-byte cap directly. */
const val MODEL_CB_PREFIX: String = "mdl:"

/** Inline-keyboard prefix for the /model provider step (two-step picker). callback_data
 *  is "mdp:<short-token>" → ProviderPickRegistry resolves to a provider id. A trailing
 *  "mdp:back" entry re-shows the provider step from the model step. The two-step layout
 *  exists because users with many models per provider blew past Telegram's per-message
 *  inline-keyboard cap (#1) and got no response at all. */
const val PROVIDER_CB_PREFIX: String = "mdp:"
const val PROVIDER_CB_BACK: String = "mdp:back"

/** How many models to show per page in the /model picker. Issue #1 escalation:
 *  one user reported a provider with ~256 models was rendered as a 30-row vertical
 *  wall (the prior `MODEL_PICKER_BUTTON_CAP` truncated to 30 with no way to see
 *  the rest from inside Telegram). 10 per page keeps the keyboard short and adds
 *  prev/next navigation that scales to arbitrary model counts. */
const val MODEL_PICKER_PAGE_SIZE: Int = 10

/**
 * Maximum characters of provider/model display text that we render inside one inline-
 * keyboard button label. The Bot API doesn't publish a per-button text cap, but a very
 * long user-set name causes Telegram to silently drop the WHOLE keyboard, leaving the
 * user with a message and no buttons. 40 chars + checkmark/circle marker fits comfortably
 * on a phone keyboard row. Strings longer than this are tail-elided with "…".
 */
private const val BUTTON_TEXT_MAX_CHARS = 40

/** Truncate [s] to [BUTTON_TEXT_MAX_CHARS] with a trailing ellipsis when needed. */
private fun clampForButton(s: String): String =
    if (s.length <= BUTTON_TEXT_MAX_CHARS) s
    else s.take(BUTTON_TEXT_MAX_CHARS - 1) + "…"

/**
 * Process-scoped registry mapping short numeric tokens to full model IDs. The
 * /model picker registers each visible button's model id under a fresh token, and
 * the callback handler resolves the token back. We can't put the model_id straight
 * into callback_data because Telegram caps it at 64 bytes and some provider model
 * IDs exceed the budget when combined with the prefix. Reset on every /model call.
 */
internal object ModelPickRegistry {
    private val byToken = ConcurrentHashMap<String, String>()
    private val nextId = AtomicInteger(0)
    fun register(modelId: String): String {
        val token = nextId.incrementAndGet().toString()
        byToken[token] = modelId
        return token
    }
    fun resolve(token: String): String? = byToken[token]
    fun clear() { byToken.clear() }
}

/**
 * Process-scoped registry mapping short numeric tokens to provider IDs for the
 * /model two-step picker. Same shape and rationale as ModelPickRegistry — provider
 * IDs are UUIDs and would overflow Telegram's 64-byte callback_data cap when
 * combined with the prefix. Reset on every fresh /model invocation.
 */
internal object ProviderPickRegistry {
    private val byToken = ConcurrentHashMap<String, String>()
    private val nextId = AtomicInteger(0)
    fun register(providerId: String): String {
        val token = nextId.incrementAndGet().toString()
        byToken[token] = providerId
        return token
    }
    fun resolve(token: String): String? = byToken[token]
    fun clear() { byToken.clear() }
}

/**
 * Who may press a button on a card this bot sent: a WHITELISTED PERSON. The chat id does not
 * count - whitelisting a group (so the bot answers there) used to make every member of it an
 * approver, standing grants included.
 */
internal fun isAuthorizedCallbackSender(sender: Long?, whitelist: Set<Long>): Boolean =
    sender != null && sender in whitelist

/**
 * Who may start an agent turn: a WHITELISTED PERSON, in a direct chat with the bot or inside a
 * group that is whitelisted as well. A whitelisted group alone used to hand every member the
 * owner's powers (free tools, his chat grants, /model, /ratelimit).
 */
internal fun isTelegramSenderAllowed(sender: Long, chatId: Long, whitelist: Set<Long>): Boolean =
    sender in whitelist && (chatId == sender || chatId in whitelist)

/** Telegram rejects a button whose callback_data exceeds 64 bytes - and with it the whole card. */
internal const val CALLBACK_DATA_MAX_BYTES = 64

/**
 * Short stand-ins for tool-call ids too long to fit in callback_data. In memory only: a card that
 * needed one and was sent before an app restart answers "expired", and the call can still be
 * answered in the app.
 */
internal object CallbackIdTokens {
    private val byToken = ConcurrentHashMap<String, String>()
    private val nextId = AtomicInteger(0)
    fun register(toolCallId: String): String {
        val token = "~" + nextId.incrementAndGet().toString(36)
        byToken[token] = toolCallId
        return token
    }
    fun resolve(token: String): String? = byToken[token]
}

/** The id to put after [longestPrefix] in a button: [toolCallId] itself, or a token when it would not fit. */
internal fun callbackIdFor(longestPrefix: String, toolCallId: String): String =
    if ((longestPrefix + toolCallId).toByteArray(Charsets.UTF_8).size <= CALLBACK_DATA_MAX_BYTES) toolCallId
    else CallbackIdTokens.register(toolCallId)

/** The tool-call id a button refers to, resolving a token; null when the token is unknown. */
internal fun resolveCallbackToolCallId(raw: String): String? =
    if (raw.startsWith("~")) CallbackIdTokens.resolve(raw) else raw

/** [trustChat]: the tap also trusts the chat (ChatService.trustOutsideText) before the call runs. */
internal data class ApprovalDecision(
    val approved: Boolean,
    val scope: ChatService.ApprovalScope,
    val label: String,
    val trustChat: Boolean = false,
)

/** How an "Allow + trust chat" is answered when the chat could not be trusted (a reply is still being written there). */
internal const val APPROVED_TRUST_NOT_SAVED = "✅ Approved (once). The chat is busy: tap I trust this chat in the app"

/**
 * The decision an approval button stands for. "Always" is not offered on Telegram (a remote,
 * shareable surface; the web companion refuses it too), and a tap on an Always button from a card
 * sent before that rule returns null so the caller refuses it instead of applying it.
 */
internal fun approvalDecisionForCallback(scopeChar: String): ApprovalDecision? = when (scopeChar) {
    APPROVAL_CB_ONCE -> ApprovalDecision(true, ChatService.ApprovalScope.Once, "✅ Approved (once)")
    APPROVAL_CB_CHAT -> ApprovalDecision(true, ChatService.ApprovalScope.ChatScope, "💬 Approved (this chat)")
    APPROVAL_CB_TRUST -> ApprovalDecision(true, ChatService.ApprovalScope.Once, "🛡 Approved, chat trusted", trustChat = true)
    APPROVAL_CB_DENY -> ApprovalDecision(false, ChatService.ApprovalScope.Once, "❌ Denied")
    else -> null
}

/** How an Allow tapped anywhere but his own private chat with the bot is answered. */
internal const val ONLY_OWNER_MAY_ALLOW = "Only the owner can allow this"

/** How a tap on a card no longer waiting is answered (answered in the app, the shade or another card). */
internal const val APPROVAL_ALREADY_HANDLED = "Already handled"

/**
 * [refusal] as sent to Telegram: with no owner chat set ([ownerChatId] null) his own chat counts as
 * someone else's too, so it says how to fix that instead of refusing him with no reason.
 */
internal fun ownerOnlyText(refusal: String, ownerChatId: Long?): String =
    if (ownerChatId == null) "$refusal ${me.rerere.rikkahub.data.ai.tools.OWNER_UNSET_HINT}" else refusal

/**
 * Only he can allow anything from Telegram (his decision, 2026-12-03): an Allow, once or for this
 * chat, from any chat other than his own private chat with the bot ([ownerChatId]) never approves
 * or grants a call, whatever the tool, /pending resends in a bridged room included; with no owner
 * chat set, no chat can. "Always" is never offered there. A Deny still works from any chat.
 */
internal fun telegramApprovalRefused(approved: Boolean, fromChatId: Long, ownerChatId: Long?): Boolean =
    approved && (ownerChatId == null || fromChatId != ownerChatId)

/**
 * Whether a button tap is refused before anything runs: outside his own private chat with the bot
 * only an approval card's buttons are answered (Allow from him only, Deny anywhere:
 * [telegramApprovalRefused]). The model picker, the doctor's repairs, an ask_user answer and any
 * button added later are his alone.
 */
internal fun telegramCallbackRefused(data: String, fromChatId: Long, ownerChatId: Long?): Boolean =
    !data.startsWith(APPROVAL_CB_PREFIX) && notOwnerChat(fromChatId, ownerChatId)

/**
 * His own private chat with the bot (never a room): a tap or an answer from it marks its
 * conversation his again. OwnerDirectChats lives in memory, so after a restart his own chat would
 * otherwise count as someone else's until his next message.
 */
internal fun isOwnerDirectChat(fromChatId: Long, ownerChatId: Long?, isRoom: Boolean): Boolean =
    ownerChatId != null && fromChatId == ownerChatId && !isRoom

/**
 * At start-up, his own private chat with the bot is marked his again ([isOwnerDirectChat]): the
 * conversation bound to [ownerChatId], unless it is a room. The room mode is read from disk, since
 * nothing has loaded the conversation yet (a room bridged to his chat is an owner channel too, so
 * that can't tell them apart); a missing conversation is not marked. The conversation marked, or null.
 */
internal suspend fun remarkOwnerDirectChat(
    ownerChatId: Long?,
    chats: me.rerere.rikkahub.data.repository.TelegramChatRepository,
    conversations: me.rerere.rikkahub.data.repository.ConversationRepository,
): Uuid? {
    val owner = ownerChatId ?: return null
    val convId = chats.getByChatId(owner)?.conversationId?.let(Uuid::parse) ?: return null
    val isRoom = conversations.getConversationById(convId)?.roomMode?.isRoom ?: return null
    if (!isOwnerDirectChat(owner, owner, isRoom)) return null
    me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(convId)
    return convId
}

/**
 * One tap on a pending approval card, from Telegram chat [fromChatId]: his own private chat is
 * marked his first ([isOwnerDirectChat]); an Allow from someone else's chat is answered
 * [ONLY_OWNER_MAY_ALLOW] and the card stays pending ([telegramApprovalRefused]); a card no longer
 * waiting is answered [APPROVAL_ALREADY_HANDLED]; anything else is acked and applied. "Allow +
 * trust chat" ([ApprovalDecision.trustChat]) trusts the chat first, so the call and the rest of the
 * turn run with its outside text cleared; when the chat can't be
 * trusted now it is still allowed once and the ack says so ([APPROVED_TRUST_NOT_SAVED]). True when
 * it was applied.
 */
internal suspend fun applyTelegramApprovalTap(
    chatService: ChatService,
    conversationId: Uuid,
    toolCallId: String,
    toolName: String,
    decision: ApprovalDecision,
    fromChatId: Long,
    ownerChatId: Long?,
    ack: suspend (String) -> Unit,
): Boolean {
    val isRoom = chatService.getConversationFlow(conversationId).value.roomMode.isRoom
    if (isOwnerDirectChat(fromChatId, ownerChatId, isRoom)) {
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(conversationId)
    }
    if (telegramApprovalRefused(decision.approved, fromChatId, ownerChatId)) {
        ack(ownerOnlyText(ONLY_OWNER_MAY_ALLOW, ownerChatId))
        return false
    }
    if (!chatService.isToolApprovalPending(conversationId, toolCallId)) {
        ack(APPROVAL_ALREADY_HANDLED)
        return false
    }
    val trustSaved = decision.trustChat && chatService.trustOutsideText(conversationId)
    ack(if (decision.trustChat && !trustSaved) APPROVED_TRUST_NOT_SAVED else decision.label)
    chatService.handleToolApproval(
        conversationId = conversationId,
        toolCallId = toolCallId,
        approved = decision.approved,
        reason = if (!decision.approved) "Denied by user via Telegram" else "",
        scope = decision.scope,
        toolName = toolName,
    )
    return true
}

/**
 * Build the tool-approval inline keyboard: Allow (once), Allow for this chat, Deny.
 *
 * No "Always": a standing app-wide grant is never given from Telegram. "Allow for this chat" is
 * offered only when the tool honours a chat grant - the install tools
 * (ToolApprovalDefaults.ASK_EVEN_IN_YOLO) and workspace tools ignore it, so the button would
 * promise something the next call does not do. A read of one host ([hostGrant],
 * ToolApprovalDefaults.hostGrantOffered) offers that host for the task instead; only his own
 * chat's Allow counts (telegramApprovalRefused). While the chat holds outside text he has not
 * cleared ([outsideText], ShellRisk.untrustedSourceInChat) it also offers "Allow + trust chat".
 */
internal fun buildApprovalKeyboard(
    toolCallId: String,
    toolName: String? = null,
    hostGrant: String? = null,
    outsideText: Boolean = false,
): JsonObject = buildJsonObject {
    val chatGrantHonoured = toolName != null &&
        toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ASK_EVEN_IN_YOLO &&
        toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ARGUMENT_SCOPED &&
        toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_CHAT_GRANT &&
        !toolName.startsWith("workspace_")
    // Every prefix has the same length, so one id (or one token) serves every button.
    val id = callbackIdFor("$APPROVAL_CB_PREFIX$APPROVAL_CB_ONCE:", toolCallId)
    put("inline_keyboard", buildJsonArray {
        addJsonArray {
            addJsonObject {
                put("text", "✅ Allow")
                put("callback_data", "$APPROVAL_CB_PREFIX${APPROVAL_CB_ONCE}:$id")
            }
            if (chatGrantHonoured) {
                addJsonObject {
                    // A shell grant covers one task, not the chat (ToolApprovalAllowList).
                    val shell = toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.TASK_SCOPED_GRANTS
                    put(
                        "text",
                        when {
                            hostGrant != null -> "💬 Allow $hostGrant for this task"
                            shell -> "💬 Allow for this task"
                            else -> "💬 Allow for this chat"
                        },
                    )
                    put("callback_data", "$APPROVAL_CB_PREFIX${APPROVAL_CB_CHAT}:$id")
                }
            }
        }
        if (outsideText) {
            addJsonArray {
                addJsonObject {
                    put("text", "🛡 Allow + trust chat")
                    put("callback_data", "$APPROVAL_CB_PREFIX${APPROVAL_CB_TRUST}:$id")
                }
            }
        }
        addJsonArray {
            addJsonObject {
                put("text", "❌ Deny")
                put("callback_data", "$APPROVAL_CB_PREFIX${APPROVAL_CB_DENY}:$id")
            }
        }
    })
}

/**
 * Build the inline keyboard for one interactive ask_user (clarify) question: one button per
 * predefined option (callback "clr:<qIdx>:<optIdx>:<toolCallId>") plus a final
 * "type your own answer" button (sel = "o"). What he types is the answer without it too; with two
 * questions open, it says which one his text is for. Open-ended questions (no options) skip this
 * keyboard entirely.
 */
internal fun buildClarifyKeyboard(toolCallId: String, qIdx: Int, options: List<String>): JsonObject =
    buildJsonObject {
        // Sized against the longest prefix this keyboard can produce, so every button fits.
        val id = callbackIdFor("$CLARIFY_CB_PREFIX$qIdx:${options.size}:", toolCallId)
        put("inline_keyboard", buildJsonArray {
            options.forEachIndexed { i, opt ->
                addJsonArray {
                    addJsonObject {
                        put("text", clampForButton(opt))
                        put("callback_data", "$CLARIFY_CB_PREFIX$qIdx:$i:$id")
                    }
                }
            }
            addJsonArray {
                addJsonObject {
                    put("text", "✍️ Other (type a reply)")
                    put("callback_data", "$CLARIFY_CB_PREFIX$qIdx:o:$id")
                }
            }
        })
    }

/**
 * Build the inline keyboard for the /model interactive picker — step 2 of the
 * two-step flow (or the only step when only one provider is enabled). One button
 * per model, one button per row, paginated at MODEL_PICKER_PAGE_SIZE.
 *
 * Telegram caps callback_data at 64 bytes; provider/model UUIDs would overflow with
 * the prefix, so ModelPickRegistry / ProviderPickRegistry map them to short tokens.
 * Caller manages registry lifetime: re-clear ModelPickRegistry between renders of
 * different pages so stale model tokens from a prior page can't fire; ProviderPick
 * tokens stay valid through the whole picker session so back/prev/next all resolve.
 *
 * Pagination row (when totalPages > 1) reuses the PROVIDER_CB_PREFIX with the form
 * `mdp:<provider-token>:<page>` — handleProviderPickCallback parses both legacy
 * `mdp:<token>` (page 0) and the paged form.
 */
internal fun buildModelKeyboard(
    allModels: List<Pair<ProviderSetting, Model>>,
    page: Int,
    providerToken: String,
    currentModelId: Uuid?,
    showBackButton: Boolean,
): JsonObject {
    val pageStart = page * MODEL_PICKER_PAGE_SIZE
    val pageSlice = allModels.drop(pageStart).take(MODEL_PICKER_PAGE_SIZE)
    val hasPrev = page > 0
    val hasNext = pageStart + MODEL_PICKER_PAGE_SIZE < allModels.size
    return buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            pageSlice.forEach { (_, model) ->
                val name = clampForButton(model.displayName.ifBlank { model.modelId })
                val marker = if (model.id == currentModelId) "✅" else "◯"
                val token = ModelPickRegistry.register(model.id.toString())
                addJsonArray {
                    addJsonObject {
                        put("text", "$marker $name")
                        put("callback_data", "$MODEL_CB_PREFIX$token")
                    }
                }
            }
            if (hasPrev || hasNext) {
                // Prev + Next on the SAME row so the keyboard stays compact even on
                // small phone screens; absent buttons are simply omitted (Telegram
                // renders the surviving button(s) full-width).
                addJsonArray {
                    if (hasPrev) {
                        addJsonObject {
                            put("text", "← Prev")
                            put("callback_data", "$PROVIDER_CB_PREFIX$providerToken:${page - 1}")
                        }
                    }
                    if (hasNext) {
                        addJsonObject {
                            put("text", "Next →")
                            put("callback_data", "$PROVIDER_CB_PREFIX$providerToken:${page + 1}")
                        }
                    }
                }
            }
            if (showBackButton) {
                addJsonArray {
                    addJsonObject {
                        put("text", "← Back to providers")
                        put("callback_data", PROVIDER_CB_BACK)
                    }
                }
            }
        })
    }
}

/** Build the "Models in <provider> — page X/Y — tap to switch:" header. Page count
 *  is suppressed when totalPages == 1 so users with small model lists don't see
 *  noise. */
internal fun buildModelPickerText(
    currentHeader: String,
    providerName: String?,  // null in single-provider mode (header doesn't repeat the name)
    modelCount: Int,
    page: Int,
): String {
    val totalPages = maxOf(1, (modelCount + MODEL_PICKER_PAGE_SIZE - 1) / MODEL_PICKER_PAGE_SIZE)
    return buildString {
        append(currentHeader)
        if (providerName != null) {
            append("Models in <b>")
            append(TelegramHtmlRenderer.escape(providerName))
            append("</b>")
        } else {
            append("Tap to switch")
        }
        if (totalPages > 1) {
            append(" — page ")
            append(page + 1)
            append("/")
            append(totalPages)
        }
        append(":")
    }
}

/**
 * Build the step-1 keyboard for the two-step /model picker — one button per
 * enabled chat-model-bearing provider. Tapping fires PROVIDER_CB_PREFIX + token.
 * Same registry/token rationale as [buildModelKeyboard]: provider IDs are UUIDs
 * and would overflow callback_data when combined with the prefix.
 */
internal fun buildProviderKeyboard(
    providers: List<ProviderSetting>,
    currentProviderId: Uuid?,
): JsonObject {
    return buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            providers.forEach { p ->
                val marker = if (p.id == currentProviderId) "✅" else "◯"
                val token = ProviderPickRegistry.register(p.id.toString())
                val chatModelCount = p.models.count { it.type == ModelType.CHAT }
                // Clamp the provider name only, not the count suffix — a clamped name
                // followed by " (12)" stays under the per-button cap even if the user
                // gave the provider an absurdly long name.
                val clampedName = clampForButton(p.name)
                addJsonArray {
                    addJsonObject {
                        put("text", "$marker $clampedName ($chatModelCount)")
                        put("callback_data", "$PROVIDER_CB_PREFIX$token")
                    }
                }
            }
        })
    }
}
