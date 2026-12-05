package me.rerere.rikkahub.data.ai.memory.saydo

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlin.uuid.Uuid
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.effectiveSource
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.dao.BehaviorDao
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.sayDoCandidateNodes
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.service.AppOrigin
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG = "SayDoMiner"
private const val HOUR_MS = 60L * 60 * 1000
private const val DAY_MS = 24 * HOUR_MS

/** The say-do layer's own preferences (the miner's watermark, the questions' day). */
internal const val SAY_DO_PREFS = "say_do"

/** behavior_event.kind values. */
object SayDoKinds {
    const val REGEN_PAIR = "regen_pair"
    const val EDIT_PAIR = "edit_pair"
    const val USER_REPHRASE = "user_rephrase"
    const val TOOL_DENIED = "tool_denied"
    const val TOOL_APPROVED = "tool_approved"
    const val COMMITMENT_DONE = "commitment_done"
    const val COMMITMENT_DROPPED = "commitment_dropped"
    const val COMMITMENT_STALE = "commitment_stale"
    const val SUGGESTION_IGNORED = "suggestion_ignored"
    const val SUGGESTION_ACTED = "suggestion_acted"
}

/** behavior_event.chat_type values. */
object ChatTypes {
    const val ROOM = "room"
    const val RESEARCH = "research"
    const val CODE = "code"
    const val TELEGRAM = "telegram"
    const val GENERAL = "general"
}

/** What one reply (or one wording of his question) looked like. */
@Serializable
data class ReplyFeatures(
    val len: Int,
    val lists: Int = 0,
    val headings: Int = 0,
    val code: Int = 0,
    val links: Int = 0,
    /** "en", "ru", "az", "other", or null when there is too little text to tell. */
    val lang: String? = null,
    val model: String? = null,
)

/** A choice of his between versions: the one he kept and the ones he passed over. */
@Serializable
data class PairFeatures(
    val kept: ReplyFeatures,
    val rejected: List<ReplyFeatures>,
    /** The language of his message the reply answered (null for his own rewordings). */
    val userLang: String? = null,
    val chatType: String? = null,
)

/** A tool call he approved or refused. */
@Serializable
data class ToolDecision(val tool: String, val reason: String? = null)

/** Event builders shared by the nightly miner and the live hooks, so both form the same dedupe key. */
object SayDoEvents {
    private const val EXCERPT_MAX = 160

    /** A commitment marked done or dropped; null for any other status. */
    fun commitmentClosed(
        id: String,
        status: String,
        atMs: Long,
        text: String? = null,
        conversationId: String? = null,
    ): BehaviorEventEntity? {
        val kind = when (status) {
            CommitmentStatus.DONE -> SayDoKinds.COMMITMENT_DONE
            CommitmentStatus.DROPPED -> SayDoKinds.COMMITMENT_DROPPED
            else -> return null
        }
        return BehaviorEventEntity(
            dedupeKey = "commitment:$id:$status",
            kind = kind,
            atMs = atMs,
            sourceConversationId = conversationId,
            subject = id,
            excerpt = text?.take(EXCERPT_MAX),
        )
    }

    internal fun excerpt(text: String): String? = text.trim().take(EXCERPT_MAX).takeIf { it.isNotEmpty() }
}

/**
 * Memory plan 2.2 - the nightly say-do miner: what he DID with what Axon gave him, as
 * behavior_event rows. Which reply he kept when he regenerated (a newer version he went back
 * from counts as passed over), what he cut when he edited a reply, how he reworded a question,
 * which tool calls he refused (his own refusals only), which commitments he kept or let go, and
 * which unasked suggestions he answered.
 *
 * Incremental: a watermark in [SAY_DO_PREFS] remembers how far chats were read. Idempotent: every
 * event has a dedupe key, so a chat read twice (touched again) adds nothing. Only chats left alone
 * for [SETTLE_MS], and never incognito, locked, headless, machine-run or room chats.
 */
class SayDoMiner(
    private val context: Context,
    private val conversationDao: ConversationDAO,
    private val nodeDao: MessageNodeDAO,
    private val behaviorDao: BehaviorDao,
    private val commitmentDao: CommitmentDao,
    /**
     * The shown nodes of chats changed in (from, to] that hold a choice of his. The default is
     * the JSON1 query; the JVM test SQLite has no JSON1, so tests hand rows in directly.
     */
    private val candidateNodes: suspend (fromMs: Long, toMs: Long) -> List<MessageNodeEntity> =
        { fromMs, toMs -> nodeDao.sayDoCandidateNodes(fromMs, toMs) },
    /** The unasked suggestions whose answers are logged ([ProactiveFeedback] sources). */
    private val suggestionSources: List<String> = listOf(
        ProactiveFeedback.FOLLOW_UPS,
        ProactiveFeedback.YESTERDAY,
        ProactiveFeedback.CHECK_THIS,
        ProactiveFeedback.SAY_DO,
        ProactiveFeedback.LAST_NIGHT,
    ),
) {
    companion object {
        /** A chat is read once it has been left alone this long. */
        const val SETTLE_MS = 6 * HOUR_MS

        /** Events older than this are deleted; the first run reads no further back. */
        const val RETENTION_MS = 180 * DAY_MS

        /** An open commitment this far past its due time counts as let go. */
        const val STALE_MS = 14 * DAY_MS

        internal const val KEY_WATERMARK = "mined_to_ms"
        private const val KEY_SUGGESTION_COUNT = "suggestion_ignored_"
        private const val KEY_SUGGESTION_DAY = "suggestion_day_"
    }

    private val prefs by lazy { context.applicationContext.getSharedPreferences(SAY_DO_PREFS, Context.MODE_PRIVATE) }

    /** Mines everything new up to [nowMs]; returns how many events were added. */
    suspend fun mine(nowMs: Long): Int {
        // An empty locked list read before it was loaded would let locked chats through.
        if (!LockedChats.loaded.value) {
            Log.i(TAG, "the locked-chat list is not loaded yet; mining waits for the next run")
            return 0
        }
        val toMs = nowMs - SETTLE_MS
        val fromMs = maxOf(prefs.getLong(KEY_WATERMARK, 0L), nowMs - RETENTION_MS)
        var added = 0
        if (toMs > fromMs) {
            added += mineChats(fromMs, toMs)
            prefs.edit { putLong(KEY_WATERMARK, toMs) }
        }
        added += mineCommitments(nowMs)
        added += mineSuggestions(nowMs)
        val pruned = behaviorDao.deleteBehaviorBefore(nowMs - RETENTION_MS)
        Log.i(TAG, "say-do: $added events added, $pruned past retention removed")
        return added
    }

    private suspend fun mineChats(fromMs: Long, toMs: Long): Int {
        var added = 0
        val byConversation = candidateNodes(fromMs, toMs).groupBy { it.conversationId }
        for ((conversationId, candidates) in byConversation) {
            val conversation = conversationDao.getConversationById(conversationId) ?: continue
            if (conversation.updateAt <= fromMs || conversation.updateAt > toMs) continue
            if (!isOwnersChat(conversation)) continue
            // Z1-A minor: a chat bound to someone else's Telegram chat holds their choices, not his.
            val chat = try {
                Uuid.parse(conversationId)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "chat id $conversationId is not a uuid; its binding is not read", e)
                null
            }
            if (chat != null && me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(chat)) continue
            val shown = nodeDao.getNodesOfConversation(conversationId)
                .mapNotNull { row -> decode(row)?.let { row to it } }
            val chatType = chatTypeOf(conversation, shown.flatMap { it.second })
            val selectedByIndex = shown.associate { (row, messages) -> row.nodeIndex to messages.getOrNull(row.selectIndex) }
            val wanted = candidates.mapTo(HashSet()) { it.id }
            for ((row, messages) in shown) {
                if (row.id !in wanted) continue
                val userLang = selectedByIndex[row.nodeIndex - 1]
                    ?.takeIf { it.role == MessageRole.USER }
                    ?.let { languageOf(textOf(it)) }
                eventsOf(row, messages, chatType, userLang).forEach { event ->
                    if (behaviorDao.insert(event) != -1L) added++
                }
            }
        }
        return added
    }

    /** Not incognito, locked, headless, run by the app, or a room. */
    private fun isOwnersChat(conversation: ConversationEntity): Boolean {
        if (conversation.isEphemeral) return false
        if (LockedChats.isLocked(conversation.id)) return false
        if (AppOrigin.isMachineChatTitle(conversation.title)) return false
        if (RoomMode.fromWire(conversation.roomMode).isRoom) return false
        val uuid = try {
            Uuid.parse(conversation.id)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "chat id ${conversation.id} is not a uuid; read as not headless", e)
            null
        }
        return uuid == null || !HeadlessConversations.isHeadless(uuid)
    }

    private fun decode(row: MessageNodeEntity): List<UIMessage>? = try {
        JsonInstant.decodeFromString<List<UIMessage>>(row.messages)
    } catch (e: IllegalArgumentException) {
        // SerializationException is an IllegalArgumentException: one unreadable node is skipped.
        Log.w(TAG, "node ${row.id} does not decode; skipped", e)
        null
    }

    private suspend fun mineCommitments(nowMs: Long): Int {
        var added = 0
        commitmentDao.closedSince(nowMs - RETENTION_MS).forEach { row ->
            val event = SayDoEvents.commitmentClosed(row.id, row.status, row.updatedAt, row.text, row.sourceConversationId)
                ?: return@forEach
            if (behaviorDao.insert(event) != -1L) added++
        }
        commitmentDao.activeOnce()
            .filter { it.status == CommitmentStatus.OPEN && it.dueAt != null && nowMs - it.dueAt > STALE_MS }
            .forEach { row ->
                val event = BehaviorEventEntity(
                    dedupeKey = "commitment:${row.id}:stale",
                    kind = SayDoKinds.COMMITMENT_STALE,
                    atMs = (row.dueAt ?: nowMs) + STALE_MS,
                    sourceConversationId = row.sourceConversationId,
                    subject = row.id,
                    excerpt = SayDoEvents.excerpt(row.text),
                )
                if (behaviorDao.insert(event) != -1L) added++
            }
        return added
    }

    /**
     * Each unasked suggestion's unanswered-day count since the last run: up = he let it pass,
     * down (or a new day at the same count) = he answered it.
     */
    private suspend fun mineSuggestions(nowMs: Long): Int {
        var added = 0
        for (source in suggestionSources) {
            val day = ProactiveFeedback.lastShownDay(context, source) ?: continue
            val count = ProactiveFeedback.ignoredDays(context, source)
            val lastCount = prefs.getInt(KEY_SUGGESTION_COUNT + source, 0)
            val lastDay = prefs.getString(KEY_SUGGESTION_DAY + source, null)
            val kind = when {
                count > lastCount -> SayDoKinds.SUGGESTION_IGNORED
                count < lastCount || day != lastDay -> SayDoKinds.SUGGESTION_ACTED
                else -> null
            }
            if (kind != null) {
                val event = BehaviorEventEntity(
                    dedupeKey = "suggestion:$source:$day:$kind",
                    kind = kind,
                    atMs = nowMs,
                    subject = source,
                )
                if (behaviorDao.insert(event) != -1L) added++
            }
            prefs.edit {
                putInt(KEY_SUGGESTION_COUNT + source, count)
                putString(KEY_SUGGESTION_DAY + source, day)
            }
        }
        return added
    }
}

/** A version the model wrote (a regenerate carries its model); an edited reply has no model, usage or finish time. */
internal fun UIMessage.isGenerated(): Boolean = modelId != null || usage != null || finishedAt != null

internal fun textOf(message: UIMessage): String =
    message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()

private fun UIMessage.atMs(): Long = createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

/**
 * The events one node holds: a regenerate pair (kept = the version shown; every other generated
 * version, a newer one he went back from included, was passed over), an edit pair per edited
 * version (against the generated version it replaced), his reworded question, and the tool calls
 * he decided.
 */
internal fun eventsOf(
    row: MessageNodeEntity,
    messages: List<UIMessage>,
    chatType: String,
    userLang: String?,
): List<BehaviorEventEntity> {
    if (messages.isEmpty()) return emptyList()
    val selected = row.selectIndex.coerceIn(0, messages.size - 1)
    val kept = messages[selected]
    val out = mutableListOf<BehaviorEventEntity>()
    val conversationId = row.conversationId
    if (messages.size > 1 && kept.role == MessageRole.ASSISTANT) {
        val keptText = textOf(kept)
        val rejected = messages.filterIndexed { i, m -> i != selected && m.isGenerated() && textOf(m).isNotEmpty() }
        if (kept.isGenerated() && keptText.isNotEmpty() && rejected.isNotEmpty()) {
            out += pairEvent(
                key = "regen:${row.id}:${kept.id}",
                kind = SayDoKinds.REGEN_PAIR,
                row = row,
                kept = kept,
                rejected = rejected,
                atMs = messages.maxOf { it.atMs() },
                chatType = chatType,
                userLang = userLang,
            )
        }
        messages.forEachIndexed { i, edited ->
            if (i == 0 || edited.isGenerated() || textOf(edited).isEmpty()) return@forEachIndexed
            val replaced = (i - 1 downTo 0).map { messages[it] }.firstOrNull { it.isGenerated() && textOf(it).isNotEmpty() }
                ?: return@forEachIndexed
            out += pairEvent(
                key = "edit:${row.id}:${edited.id}",
                kind = SayDoKinds.EDIT_PAIR,
                row = row,
                kept = edited,
                rejected = listOf(replaced),
                atMs = edited.atMs(),
                chatType = chatType,
                userLang = userLang,
            )
        }
    }
    if (messages.size > 1 && kept.role == MessageRole.USER && kept.appOrigin == null) {
        val keptText = textOf(kept)
        // A regenerate at his question copies it unchanged: only a different wording counts.
        val reworded = messages.filterIndexed { i, m -> i != selected && textOf(m).let { it.isNotEmpty() && it != keptText } }
        if (keptText.isNotEmpty() && reworded.isNotEmpty()) {
            out += pairEvent(
                key = "rephrase:${row.id}:${kept.id}",
                kind = SayDoKinds.USER_REPHRASE,
                row = row,
                kept = kept,
                rejected = reworded,
                atMs = messages.maxOf { it.atMs() },
                chatType = chatType,
                userLang = null,
            )
        }
    }
    messages.forEach { message ->
        message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
            val state = tool.approvalState
            val (kind, reason) = when {
                state is ToolApprovalState.Approved -> SayDoKinds.TOOL_APPROVED to null
                // Only his own refusal: the safety floor, an unattended run or a cut-off reply are not his choice.
                state is ToolApprovalState.Denied && state.effectiveSource == DenialSource.USER ->
                    SayDoKinds.TOOL_DENIED to state.reason.trim().take(200).takeIf { it.isNotEmpty() }
                else -> return@forEach
            }
            out += BehaviorEventEntity(
                dedupeKey = "tool:${message.id}:${tool.toolCallId}",
                kind = kind,
                atMs = message.atMs(),
                sourceConversationId = conversationId,
                chatType = chatType,
                modelId = message.modelId?.toString(),
                subject = tool.toolName,
                featuresJson = JsonInstant.encodeToString(ToolDecision.serializer(), ToolDecision(tool.toolName, reason)),
            )
        }
    }
    return out
}

private fun pairEvent(
    key: String,
    kind: String,
    row: MessageNodeEntity,
    kept: UIMessage,
    rejected: List<UIMessage>,
    atMs: Long,
    chatType: String,
    userLang: String?,
): BehaviorEventEntity {
    val features = PairFeatures(
        kept = replyFeatures(kept),
        rejected = rejected.map(::replyFeatures),
        userLang = userLang,
        chatType = chatType,
    )
    return BehaviorEventEntity(
        dedupeKey = key,
        kind = kind,
        atMs = atMs,
        sourceConversationId = row.conversationId,
        chatType = chatType,
        modelId = kept.modelId?.toString(),
        subject = row.id,
        featuresJson = JsonInstant.encodeToString(PairFeatures.serializer(), features),
        excerpt = SayDoEvents.excerpt(textOf(kept)),
    )
}

private val LIST_LINE = Regex("""(?m)^\s*(?:[-*•]|\d+[.)])\s+\S""")
private val HEADING_LINE = Regex("""(?m)^#{1,6}\s+\S""")
private val CODE_FENCE = Regex("""(?m)^\s*```""")
private val LINK = Regex("""https?://\S+""")

internal fun replyFeatures(message: UIMessage): ReplyFeatures {
    val text = textOf(message)
    return ReplyFeatures(
        len = text.length,
        lists = LIST_LINE.findAll(text).count(),
        headings = HEADING_LINE.findAll(text).count(),
        code = (CODE_FENCE.findAll(text).count() + 1) / 2,
        links = LINK.findAll(text).count(),
        lang = languageOf(text),
        model = message.modelId?.toString(),
    )
}

/** Letters only Azerbaijani (or Turkish) Latin uses; the plain capital I is English too, so it is left out. */
private const val AZ_LETTERS = "əğıöüşçƏĞİÖÜŞÇ"

/**
 * The language of [text] by script: Cyrillic is Russian; Latin with ə, or with enough of
 * ğ ı ö ü ş ç, is Azerbaijani; other Latin is English. Null under three letters.
 */
internal fun languageOf(text: String): String? {
    var latin = 0
    var cyrillic = 0
    var other = 0
    var azLetters = 0
    var schwa = false
    for (ch in text) {
        if (!ch.isLetter()) continue
        when (Character.UnicodeScript.of(ch.code)) {
            Character.UnicodeScript.LATIN -> {
                latin++
                if (ch in AZ_LETTERS) azLetters++
                if (ch == 'ə' || ch == 'Ə') schwa = true
            }
            Character.UnicodeScript.CYRILLIC -> cyrillic++
            else -> other++
        }
    }
    if (latin + cyrillic + other < 3) return null
    return when {
        other > latin + cyrillic -> "other"
        cyrillic > latin -> "ru"
        schwa || (azLetters >= 2 && azLetters * 50 >= latin) -> "az"
        else -> "en"
    }
}

private val RESEARCH_TOOLS = setOf("deep_research", "research_digest")
private const val TELEGRAM_TITLE_PREFIX = "[Telegram"

/**
 * The kind of chat: a room, a Telegram chat, research (a research depth or a research tool),
 * code (a workspace, or code blocks in two or more messages), else general.
 */
internal fun chatTypeOf(conversation: ConversationEntity, messages: List<UIMessage>): String = when {
    RoomMode.fromWire(conversation.roomMode).isRoom -> ChatTypes.ROOM
    conversation.title.startsWith(TELEGRAM_TITLE_PREFIX) -> ChatTypes.TELEGRAM
    messages.any { it.researchDepth != null } ||
        messages.any { m -> m.parts.any { it is UIMessagePart.Tool && it.toolName in RESEARCH_TOOLS } } -> ChatTypes.RESEARCH
    conversation.workspaceCwd.isNotBlank() || messages.count { CODE_FENCE.containsMatchIn(textOf(it)) } >= 2 -> ChatTypes.CODE
    else -> ChatTypes.GENERAL
}
