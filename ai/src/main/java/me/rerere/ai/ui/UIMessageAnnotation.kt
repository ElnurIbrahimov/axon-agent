package me.rerere.ai.ui

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder

@Serializable
sealed class UIMessageAnnotation {
    @Serializable
    @SerialName("url_citation")
    data class UrlCitation(
        val title: String,
        val url: String
    ) : UIMessageAnnotation()

    /**
     * SOTA round - memory transparency: the ids of the memory rows that were injected into
     * this turn's prompt. Rides the persisted annotations list (no schema change); the chat
     * renders it as an "N memories used" chip that opens a live view/edit/forget sheet.
     */
    @Serializable
    @SerialName("recalled_memory")
    data class RecalledMemory(
        val ids: List<Int>,
        val count: Int,
        // Per-id recall signals as compact "id:ARM:bucket:detail" codes
        // (empty for turns recalled before the feature).
        val signals: List<String> = emptyList(),
    ) : UIMessageAnnotation()

    /**
     * SOTA round C - plan->act->reflect: the execution plan drafted before a task-shaped
     * turn (fast-model planning pass), attached to the final assistant message. Rides the
     * persisted annotations list (no schema change); the chat renders it as a collapsible
     * Plan block.
     */
    @Serializable
    @SerialName("plan")
    data class Plan(
        val steps: List<String>,
        /**
         * SOTA plan 6.3 - per-step status ("pending"/"running"/"done"/"failed") updated
         * while the turn streams. Empty on old rows (decodes to the default); the card
         * then renders every step without status marks.
         */
        val statuses: List<String> = emptyList(),
    ) : UIMessageAnnotation()

    /**
     * SOTA round C - plan->act->reflect: the outcome of the reflection pass on a turn that
     * force-ended (max steps / loop guard). [gaveUp] = the agent decided another attempt
     * won't help ([note] = why); otherwise [note] is the corrective guidance the single
     * retry ran with. Rides the persisted annotations list (no schema change).
     */
    @Serializable
    @SerialName("reflection")
    data class Reflection(
        val gaveUp: Boolean,
        val note: String,
    ) : UIMessageAnnotation()

    /**
     * Rooms: why this member spoke ([reason]: "host", "named", "everyone", "reply", "handoff",
     * "continued", "open_floor", "panel", "summary", ...) and, for a hand-off, which member
     * asked ([addressedBy], a member id). The chat draws "Marianne -> Rex" from it.
     */
    @Serializable
    @SerialName("room_turn")
    data class RoomTurn(
        val reason: String,
        val addressedBy: String? = null,
        /** For a duplicate: the message it repeats (it folds under that one). */
        val target: String? = null,
        /**
         * Lead first: what the call after the lead gave this member to say ("add" or "push_back").
         * Null on older rows and on every other turn.
         */
        val stance: String? = null,
        /** That one line, for a turn with a [stance]; on an aside's line, the aside's result. */
        val gist: String? = null,
        /**
         * For a duplicate: its turn wrote without reading the reply it repeats (a blind draft, or a
         * turn that began while that reply was still being written), so its agreement is
         * independent. Null = not recorded (older rows).
         */
        val blind: Boolean? = null,
        /**
         * A member's second turn on the same message that changed its mind ("CHANGED: …"): its
         * earlier view in a few words ("" = it did not say). Null on every other reply.
         */
        val changedFrom: String? = null,
        /**
         * What moved a changed mind, once asked (one fast call, kept here): "new_fact" or
         * "majority", the colleague's sentence word for word, and that colleague (a member id).
         */
        val changeLabel: String? = null,
        val changeQuote: String? = null,
        val changeBy: String? = null,
        /**
         * A member's first answer it changed its mind from later in the round, when the later turn
         * has no reply that carries it (a react-round 👍, or a react reply that was only its view).
         * Null on every other reply.
         */
        val changedLater: Boolean? = null,
        /**
         * An aside's line in its parent room (reason "aside"): the aside, a conversation id.
         * Null on every other message.
         */
        val aside: String? = null,
        /** On an aside's line: the members who were in it (member ids). */
        val asideWith: List<String>? = null,
        /** On an aside's line: the newest member reply its result read (a message id). */
        val asideUpTo: String? = null,
    ) : UIMessageAnnotation()

    /**
     * Rooms: reactions on this message. [Reaction.from] is a member id or "owner"; [Reaction.kind]
     * is react (an agent's emoji), agree, dup (a near-copy folded here) or ack (the owner's thanks).
     */
    @Serializable
    @SerialName("reactions")
    data class Reactions(val items: List<Reaction>) : UIMessageAnnotation()

    /**
     * Rooms: a team task's final answer, with how each board item it cites is backed
     * ([TeamProofItem.verdict]: verified, unverified, not_done or unknown).
     */
    @Serializable
    @SerialName("team_report")
    data class TeamReport(val taskId: String, val goal: String = "", val proofs: List<TeamProofItem> = emptyList()) : UIMessageAnnotation()

    /**
     * Rooms: the agents who answered back different options ([positions]); [decided] is the
     * member the owner went with, or "settle" when he let them settle it.
     */
    @Serializable
    @SerialName("room_split")
    data class RoomSplit(val positions: List<SplitPositionItem>, val decided: String? = null) : UIMessageAnnotation()

    /**
     * Who wrote a user message that is not his: someone in a Telegram chat bridged to this
     * conversation (their Telegram name). A room shows the line under this name, never his.
     */
    @Serializable
    @SerialName("sender")
    data class Sender(val name: String) : UIMessageAnnotation()

    /** A note the owner sent while this reply was being written; the model read it before part [partIndex]. */
    @Serializable
    @SerialName("steer")
    data class Steer(val text: String, val partIndex: Int, val atMs: Long = 0) : UIMessageAnnotation()

    /**
     * His "I trust this chat", tapped at [atMs] (epoch milliseconds). Outside text read before it no
     * longer makes risky actions ask in this chat: a tool call counts again only when it started
     * after [atMs]; a part with no start time, and the outside text a message of his carries, count
     * only when their message sits after the one holding this mark. It goes on the newest message
     * with no unfinished tool call and rides the persisted annotations list (no schema change).
     */
    @Serializable
    @SerialName("outside_text_cleared")
    data class OutsideTextCleared(val atMs: Long) : UIMessageAnnotation()
}

@Serializable
data class SplitPositionItem(val member: String, val gist: String, val messageId: String)

@Serializable
data class TeamProofItem(
    val ref: String,
    val title: String = "",
    val by: String? = null,
    val verdict: String,
    val tools: List<String> = emptyList(),
)

@Serializable
data class Reaction(
    val emoji: String,
    val from: String,
    val kind: String = "react",
    /** For kind "dup": the folded message. */
    val messageId: String? = null,
)

/** [this] with [reaction] added (one per sender and emoji; a dup per folded message). */
fun List<UIMessageAnnotation>.withReaction(reaction: Reaction): List<UIMessageAnnotation> {
    val existing = filterIsInstance<UIMessageAnnotation.Reactions>().firstOrNull()?.items.orEmpty()
    val duplicate = existing.any {
        it.from == reaction.from && it.emoji == reaction.emoji && it.kind == reaction.kind && it.messageId == reaction.messageId
    }
    if (duplicate) return this
    return filterNot { it is UIMessageAnnotation.Reactions } + UIMessageAnnotation.Reactions(existing + reaction)
}

/**
 * Reads the annotations list one entry at a time and skips any entry this build does not know
 * (written by a newer build), so a message never fails to load because of a new annotation kind.
 */
object TolerantAnnotationListSerializer : KSerializer<List<UIMessageAnnotation>> {
    private val delegate = ListSerializer(UIMessageAnnotation.serializer())
    override val descriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<UIMessageAnnotation>) =
        delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<UIMessageAnnotation> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val array = jsonDecoder.decodeJsonElement() as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            try {
                jsonDecoder.json.decodeFromJsonElement(UIMessageAnnotation.serializer(), element)
            } catch (unknown: SerializationException) {
                null
            } catch (bad: IllegalArgumentException) {
                null
            }
        }
    }
}
