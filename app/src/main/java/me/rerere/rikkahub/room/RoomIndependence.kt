package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import kotlin.uuid.Uuid

/** How one member came to agree with another: the word after "Rex agrees" (first match wins). */
enum class RoomAgreementKind {
    /** Both cite sources, and every one of the agreer's is also the other's: one source, said twice. */
    SAME_SOURCE,

    /** It read the other's answer before it wrote: a chime-in, a react round, a hand-off, a 👍. */
    AFTER_READING,

    /** It wrote without seeing the other's answer: a blind draft, everyone at once. */
    INDEPENDENTLY,
}

/** [from] agrees with [with]'s reply [messageId]; [kind] null when it cannot be told (an older fold). */
data class RoomAgreement(val messageId: Uuid, val from: Uuid, val with: Uuid, val kind: RoomAgreementKind?)

/** One owner message, what the room wrote after it, and his next message (null for the last round). */
data class RoomRoundSpan(val anchor: UIMessage, val replies: List<UIMessage>, val next: UIMessage?)

/** RoomTurn reason of a reply folded as a near-copy under the reply it repeats. */
internal const val ROOM_FOLDED_REASON = "duplicate"

/** The reason a room message recorded ([UIMessageAnnotation.RoomTurn.reason]), or null. */
internal fun roomReasonOf(message: UIMessage): String? =
    message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.reason

/** A member id as reactions and records store it; null for "owner" or anything else. */
internal fun roomMemberId(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (notAnId: IllegalArgumentException) {
    null
}

/** The replies of a round that show: members' words, not passes, failures or folded near-copies. */
internal fun roomShownReplies(round: List<UIMessage>): List<UIMessage> = round.filter { message ->
    message.role == MessageRole.ASSISTANT && !RoomPass.isDropped(message) &&
        roomReasonOf(message) != ROOM_FOLDED_REASON && message.toText().isNotBlank()
}

/**
 * C1 - agreement you can trust. A fold reads as corroboration even when two models echoed one web
 * page, or one simply read the other. Each agreement is told apart from what the app already has:
 * whether the agreeing turn read the reply it agrees with, the sources on the replies (search
 * results, the provider's citations) and the sources members gave their claims. No model call.
 *
 * The links on a reply's tool results are read by the caller ([links]): the chat already parses
 * them for its "Sources" chip, and this package stays free of the UI.
 */
object RoomIndependence {

    private const val DUP = "dup"
    private val AGREE_KINDS = setOf("agree", DUP)
    private val URL_START = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)+(/|\\?|$)")

    /** The key of [from]'s agreement on [messageId] (as a reaction records them). */
    fun key(messageId: Uuid, from: String): String = "$messageId|$from"

    /**
     * Same source when both cite sources and every one of [fromSources] is one of [withSources];
     * else after reading when the agreer saw the other's answer ([saw]); else independently.
     * Null when it is not known how the agreer wrote and the sources do not settle it.
     */
    fun classify(fromSources: Set<String>, withSources: Set<String>, saw: Boolean?): RoomAgreementKind? = when {
        fromSources.isNotEmpty() && withSources.isNotEmpty() && withSources.containsAll(fromSources) -> RoomAgreementKind.SAME_SOURCE
        saw == true -> RoomAgreementKind.AFTER_READING
        saw == false -> RoomAgreementKind.INDEPENDENTLY
        else -> null
    }

    /**
     * Whether the folded near-copy [copy] was written having read the reply it repeats, as the fold
     * recorded it ([RoomMemberTurn.read] at fold time); null when not recorded.
     */
    fun saw(copy: UIMessage): Boolean? =
        copy.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.blind?.not()

    /** The transcript cut into rounds: each owner message and what followed it, up to his next (an aside's line opens none). */
    fun rounds(messages: List<UIMessage>): List<RoomRoundSpan> {
        val starts = messages.indices.filter { RoomAside.opensRound(messages[it]) }
        return starts.mapIndexed { i, start ->
            val end = starts.getOrNull(i + 1)
            RoomRoundSpan(messages[start], messages.subList(start + 1, end ?: messages.size), end?.let(messages::get))
        }
    }

    /**
     * Every agreement in [messages], keyed by [key]: a reply folded as a near-copy, an agree-only
     * answer, a 👍 on another member's reply. [claims] are the room's claims list; [links] the links
     * a reply's tool results carry.
     */
    fun agreements(
        messages: List<UIMessage>,
        hostId: Uuid,
        claims: List<RoomClaimEntity>,
        links: (UIMessage) -> List<String>,
        msOf: (LocalDateTime) -> Long = ::epochMs,
    ): Map<String, RoomAgreement> =
        rounds(messages).flatMap { round -> roundAgreements(round, hostId, claims, links, msOf) }
            .associateBy { key(it.messageId, it.from.toString()) }

    /** The agreements of one round; its sources are read (search results parsed) only when someone agreed. */
    internal fun roundAgreements(
        round: RoomRoundSpan,
        hostId: Uuid,
        claims: List<RoomClaimEntity>,
        links: (UIMessage) -> List<String>,
        msOf: (LocalDateTime) -> Long = ::epochMs,
    ): List<RoomAgreement> {
        val found = agreeing(round.replies, hostId)
        if (found.isEmpty()) return emptyList()
        val sources = sources(round, hostId, claims, links, msOf)
        val byId = round.replies.associateBy { it.id }
        return found.map { (message, from, with, reaction) ->
            val saw = if (reaction.kind == DUP) {
                reaction.messageId?.let(::roomMemberId)?.let(byId::get)?.let(::saw)
            } else {
                // An agree-only answer and a 👍 come from a turn that read the reply they land on.
                true
            }
            RoomAgreement(message.id, from, with, classify(sources[from].orEmpty(), sources[with].orEmpty(), saw))
        }
    }

    /** Each member's sources in the round [anchorId] opened: on its replies, and on the claims it made then. */
    fun roundSources(
        messages: List<UIMessage>,
        anchorId: Uuid,
        hostId: Uuid,
        claims: List<RoomClaimEntity>,
        links: (UIMessage) -> List<String>,
        msOf: (LocalDateTime) -> Long = ::epochMs,
    ): Map<Uuid, Set<String>> =
        rounds(messages).firstOrNull { it.anchor.id == anchorId }?.let { sources(it, hostId, claims, links, msOf) }.orEmpty()

    /**
     * A member's model maker in [round], from what it wrote there (its reply or its folded
     * near-copy) and nothing else: a reaction-only agreer has none (the 👍 may come from the call
     * after the lead, not its own model). [makerOfModel] names a model's maker, null when unknown.
     */
    fun writtenMaker(round: List<UIMessage>, hostId: Uuid, makerOfModel: (Uuid) -> String?): (Uuid) -> String? = { member ->
        round.lastOrNull { it.role == MessageRole.ASSISTANT && (it.speakerId ?: hostId) == member && it.modelId != null }
            ?.modelId?.let(makerOfModel)
    }

    /** One agreement as a reaction records it: on [message], from [from], agreeing with [with]. */
    internal data class Agreeing(val message: UIMessage, val from: Uuid, val with: Uuid, val reaction: Reaction)

    /**
     * Agreements among [replies], in reply order: a fold, an agree-only answer or a 👍 from another
     * member (not his own hearts). The closing line and the lone dissent read agreement from here.
     */
    internal fun agreeing(replies: List<UIMessage>, hostId: Uuid): List<Agreeing> = replies
        .filter { it.role == MessageRole.ASSISTANT }
        .flatMap { reply ->
            val with = reply.speakerId ?: hostId
            reply.annotations.filterIsInstance<UIMessageAnnotation.Reactions>()
                .flatMap { it.items }
                .filter { it.kind in AGREE_KINDS || (it.kind == "react" && it.emoji == RoomCommit.AGREE_EMOJI) }
                .mapNotNull { reaction ->
                    roomMemberId(reaction.from)?.takeIf { it != with }?.let { from -> Agreeing(reply, from, with, reaction) }
                }
        }

    private fun sources(
        round: RoomRoundSpan,
        hostId: Uuid,
        claims: List<RoomClaimEntity>,
        links: (UIMessage) -> List<String>,
        msOf: (LocalDateTime) -> Long,
    ): Map<Uuid, Set<String>> {
        val out = HashMap<Uuid, MutableSet<String>>()
        round.replies.filter { it.role == MessageRole.ASSISTANT }.forEach { message ->
            val found = sourcesOf(message, links)
            if (found.isNotEmpty()) out.getOrPut(message.speakerId ?: hostId) { mutableSetOf() } += found
        }
        val from = msOf(round.anchor.createdAt)
        val until = round.next?.let { msOf(it.createdAt) } ?: Long.MAX_VALUE
        claims.filter { it.createdAtMs in from until until && it.status != RoomClaimEntity.Status.WITHDRAWN.wire }.forEach { claim ->
            val author = claim.author?.let(::roomMemberId) ?: return@forEach
            val source = claim.source?.let(::sourceKey) ?: return@forEach
            out.getOrPut(author) { mutableSetOf() } += source
        }
        return out
    }

    /** The sources on one reply: its tool results' links ([links]) and the provider's own citations. */
    fun sourcesOf(message: UIMessage, links: (UIMessage) -> List<String>): Set<String> =
        (links(message) + message.annotations.filterIsInstance<UIMessageAnnotation.UrlCitation>().map { it.url })
            .mapNotNull(::sourceKey)
            .toSet()

    /**
     * One source as a comparable key: a link as host and path (no scheme, "www.", fragment or
     * trailing slash; the query kept), anything else as its words in lower case. Null when blank.
     */
    fun sourceKey(raw: String): String? {
        val text = raw.trim().replace(Regex("\\s+"), " ").lowercase()
        if (text.isEmpty()) return null
        val bare = text.substringAfter("://")
        if (("://" !in text && !URL_START.containsMatchIn(text)) || ' ' in bare) return text
        val link = bare.substringBefore('#')
        val hostEnd = link.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) link.length else it }
        val host = link.substring(0, hostEnd).removePrefix("www.")
        val rest = link.substring(hostEnd)
        val path = rest.substringBefore('?').trimEnd('/')
        val query = rest.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
        return host + path + query
    }

    private fun epochMs(time: LocalDateTime): Long = time.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
}

/**
 * [RoomIndependence.agreements] kept per round: a round whose messages, next owner message and the
 * claims list are the same objects as last time is not read again, so a new message reads only its
 * own round instead of the whole transcript (and its search results).
 */
class RoomAgreementCache {

    private class Entry(
        val anchor: UIMessage,
        val replies: List<UIMessage>,
        val next: UIMessage?,
        val claims: List<RoomClaimEntity>,
        val found: List<RoomAgreement>,
    )

    private val entries = HashMap<Uuid, Entry>()

    /** Rounds read so far (not taken from the cache). */
    var roundsRead: Int = 0
        private set

    fun agreements(
        messages: List<UIMessage>,
        hostId: Uuid,
        claims: List<RoomClaimEntity>,
        links: (UIMessage) -> List<String>,
    ): Map<String, RoomAgreement> {
        val rounds = RoomIndependence.rounds(messages)
        val found = rounds.flatMap { round ->
            val kept = entries[round.anchor.id]?.takeIf { it.matches(round, claims) }
            kept?.found ?: RoomIndependence.roundAgreements(round, hostId, claims, links).also {
                roundsRead++
                entries[round.anchor.id] = Entry(round.anchor, round.replies.toList(), round.next, claims, it)
            }
        }
        // Rounds no longer in the transcript (deleted, a branch switched) are dropped.
        entries.keys.retainAll(rounds.mapTo(HashSet()) { it.anchor.id })
        return found.associateBy { RoomIndependence.key(it.messageId, it.from.toString()) }
    }

    private fun Entry.matches(round: RoomRoundSpan, claims: List<RoomClaimEntity>): Boolean =
        anchor === round.anchor && next === round.next && this.claims == claims &&
            replies.size == round.replies.size && replies.indices.all { replies[it] === round.replies[it] }
}

/**
 * The round's line under the closing line, only when two or more agree: "3 agree · 3 makers ·
 * 4 sources"; "3 agree · 1 source between them" (amber: one source behind all of them); with a
 * lone dissent, "2 agree · Vera dissents". No other meters.
 */
data class RoomRoundLine(val agree: Int, val makers: Int, val sources: Int, val dissenter: Uuid? = null) {

    /** One source between them: the line warns (amber). */
    val oneSource: Boolean get() = dissenter == null && sources == 1

    /** The line's words: string resources in the app. */
    class Words(
        val agree: (Int) -> String,
        val makers: (Int) -> String,
        val sources: (Int) -> String,
        val oneSource: String,
        val dissents: (String) -> String,
        val separator: String = " · ",
    )

    /** [nameOf] is null for a member no longer in the room (its dissent is then not named). */
    fun text(words: Words, nameOf: (Uuid) -> String?): String {
        val dissent = dissenter?.let(nameOf)
        val parts = when {
            dissent != null -> listOf(words.agree(agree), words.dissents(dissent))
            oneSource -> listOf(words.agree(agree), words.oneSource)
            else -> listOfNotNull(
                words.agree(agree),
                makers.takeIf { it > 0 }?.let(words.makers),
                sources.takeIf { it > 1 }?.let(words.sources),
            )
        }
        return parts.joinToString(words.separator)
    }

    companion object {
        /**
         * The line for [agreeing] (the closing line's agreers and the one they agree with), or null
         * when fewer than two agree. [makerOf]: the maker of what a member wrote this round
         * ([RoomIndependence.writtenMaker]), null for none; [sourcesOf]: its sources this round.
         */
        fun of(agreeing: List<Uuid>, dissenter: Uuid?, makerOf: (Uuid) -> String?, sourcesOf: (Uuid) -> Set<String>): RoomRoundLine? {
            val members = agreeing.distinct()
            if (members.size < 2) return null
            return RoomRoundLine(
                agree = members.size,
                makers = members.mapNotNull(makerOf).distinct().size,
                sources = members.flatMap(sourcesOf).distinct().size,
                dissenter = dissenter,
            )
        }
    }
}
