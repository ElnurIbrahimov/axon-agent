package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * One room transcript, projected for the member who speaks next.
 *
 * The room's messages are stored once. The request a member is sent shows the same history from
 * its own seat:
 *
 *  - its OWN earlier replies stay assistant turns, untouched (reasoning, signatures and tools
 *    included: providers replay them);
 *  - everyone else, the owner included, arrives as a USER turn wrapped as
 *    `<msg from="Rex">…</msg>`. Peers used to stay assistant turns with a `[Name]` prefix, which
 *    models read as their own words; their reasoning, signatures and tool calls were replayed as
 *    if the speaker had made them;
 *  - a peer's tool activity becomes one line, "(Rex used search web ×3)": the results live on the
 *    board, and another model's tool calls are not the speaker's to replay;
 *  - silent turns (pass / failure markers, blank peer turns) are dropped: an empty assistant
 *    message is rejected by Anthropic and Gemini, and a wall of blanks invites chatter.
 *
 * A 1:1 chat is not touched at all: [project] returns the input unchanged when [selfId] is null,
 * so an ordinary turn keeps a byte-identical request (prompt caching depends on that).
 *
 * Deterministic and append-only: the same stored message always projects to the same bytes, so
 * each member's cached prefix stays valid as the room grows.
 */
object RoomProjection {

    /** `appOrigin` of a projected peer turn (never stored). */
    const val PEER_ORIGIN = "room_peer"

    /** The name a turn by an id nobody knows is shown under. */
    const val UNKNOWN_MEMBER = "another assistant"

    /**
     * @param messages the request history, already clipped/compacted by the caller.
     * @param selfId the member taking this turn; null for a 1:1 turn (returns [messages] as-is).
     * @param hostId the conversation's own assistant: the owner of any untagged assistant turn
     *   (every turn written before rooms).
     * @param names member id -> display name.
     * @param ownerName how the human is named in `<msg from="…">`.
     *
     * Someone else's turn in a bridged room reaches here already without the standup rounds
     * ([RoomHistory], applied where the turn loads the room).
     */
    fun project(
        messages: List<UIMessage>,
        selfId: Uuid?,
        hostId: Uuid,
        names: Map<Uuid, String>,
        ownerName: String = DEFAULT_OWNER,
    ): List<UIMessage> {
        if (selfId == null) return messages
        val owner = safeName(ownerName.ifBlank { DEFAULT_OWNER })
        val lastIndex = messages.lastIndex
        val byId = messages.associateBy { it.id }
        val out = ArrayList<UIMessage>(messages.size)
        messages.forEachIndexed { index, message ->
            when {
                // Taking turns, a pass is a marker in the transcript: a short note, so the others
                // (and the member itself) know it was there. A failure stays out.
                RoomPass.isMarker(message) -> {
                    val who = message.speakerId ?: hostId
                    out += note(message, "(${if (who == selfId) "you" else nameOf(who, names)} passed)\n")
                }
                RoomPass.isDropped(message) -> Unit
                // A whisper (and the answer to it) is for one member only.
                whisperFor(message, hostId)?.let { it != selfId } == true -> Unit
                isOwnerTurn(message) -> out += withNote(asOwnerTurn(message, owner, names, byId), doneOn(message, selfId, names))
                message.role != MessageRole.ASSISTANT -> out += message
                else -> {
                    val speaker = message.speakerId ?: hostId
                    if (speaker == selfId) {
                        // The speaker's own blank turn survives only as the head of this request.
                        if (!isBlank(message) || index == lastIndex) {
                            out += message
                            // Its own turn stays as it was written: what the others did about it follows it.
                            if (index != lastIndex) doneOn(message, selfId, names)?.let { out += note(message, "(on your message above: $it)\n") }
                        }
                    } else if (!isFoldedCopy(message)) {
                        // (A near-copy folded under the reply it repeats adds nothing for the others.)
                        asPeerTurn(message, nameOf(speaker, names))?.let { out += withNote(it, doneOn(message, selfId, names)) }
                    }
                }
            }
        }
        return out
    }

    /**
     * What members did about [message] without writing, as one short line: "Leonie reacted 😂,
     * Vera agreed, you passed" (D5: a quiet member is still a participant). His own thank-you
     * hearts are left out: his words already say it. Null when nobody did anything.
     */
    private fun doneOn(message: UIMessage, selfId: Uuid, names: Map<Uuid, String>): String? {
        val done = message.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }.mapNotNull { reaction ->
            val who = parseId(reaction.from) ?: return@mapNotNull null
            val name = if (who == selfId) "you" else nameOf(who, names)
            when (reaction.kind) {
                "ack" -> null
                RoomPass.REACTION_KIND -> "$name passed"
                "dup", "agree" -> "$name agreed"
                else -> reaction.emoji.trim().takeIf { it.isNotEmpty() }?.let { "$name reacted $it" }
            }
        }.distinct()
        return done.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    /** [projected] with "(…)" after its closing tag. */
    private fun withNote(projected: UIMessage, done: String?): UIMessage {
        if (done == null) return projected
        val parts = projected.parts.toMutableList()
        val last = parts.lastOrNull() as? UIMessagePart.Text
        val line = "($done)\n"
        if (last != null) parts[parts.lastIndex] = UIMessagePart.Text(last.text + line) else parts += UIMessagePart.Text(line)
        return projected.copy(parts = parts)
    }

    /** A short note from the app in [source]'s place: a user turn, like a colleague's. */
    private fun note(source: UIMessage, text: String) = UIMessage(
        id = source.id,
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = source.createdAt,
        speakerId = source.speakerId,
        appOrigin = PEER_ORIGIN,
    )

    /**
     * Who alone may see [message] when it is a whisper: the member the owner whispered to, or
     * the member who answered one. Null for everything else.
     */
    fun whisperFor(message: UIMessage, hostId: Uuid): Uuid? {
        val turn = message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>()
            .firstOrNull { it.reason == WHISPER_REASON } ?: return null
        return if (message.role == MessageRole.ASSISTANT) message.speakerId ?: hostId else turn.addressedBy?.let(::parseId)
    }

    /**
     * How the owner's message records whom it is for: a reply to [replyTo], a whisper only it
     * sees, or a request to hear it out ("Hear X out"). Null when it is for nobody in particular.
     */
    fun ownerTag(replyTo: Uuid?, whisper: Boolean, hearOut: Boolean, replyToMessage: Uuid? = null): UIMessageAnnotation.RoomTurn? = replyTo?.let {
        UIMessageAnnotation.RoomTurn(
            reason = when {
                whisper -> WHISPER_REASON
                hearOut -> HEAR_OUT_REASON
                else -> REPLY_REASON
            },
            addressedBy = it.toString(),
            // A swipe-reply: the message he replied to, so its answer quotes that one (A7).
            target = replyToMessage?.takeIf { !whisper && !hearOut }?.toString(),
        )
    }

    /**
     * What [member] said that the owner's [anchor] replies to: the message he swiped, when it is
     * one of hers, else her latest message. Null when she said nothing.
     */
    fun repliedText(anchor: UIMessage?, messages: List<UIMessage>, member: Uuid): String? {
        repliedMessage(anchor, messages)?.let { return it.toText() }
        return messages.lastOrNull { it.role == MessageRole.ASSISTANT && it.speakerId == member }?.toText()
    }

    /** The message the owner's [anchor] swipe-replies to, when it is still in [messages]. */
    private fun repliedMessage(anchor: UIMessage?, messages: Collection<UIMessage>): UIMessage? {
        val id = anchor?.annotations?.filterIsInstance<UIMessageAnnotation.RoomTurn>()
            ?.firstOrNull { it.reason == REPLY_REASON }?.target?.let(::parseId) ?: return null
        // Never a whispered answer: its words would ride his message to every member.
        return messages.firstOrNull { message ->
            message.id == id && message.role == MessageRole.ASSISTANT &&
                message.annotations.none { it is UIMessageAnnotation.RoomTurn && it.reason == WHISPER_REASON }
        }
    }

    /** The member the owner's [message] asks to hear out ("Hear X out"); null for any other message. */
    fun hearOutFor(message: UIMessage): Uuid? {
        if (message.role != MessageRole.USER) return null
        return message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>()
            .firstOrNull { it.reason == HEAR_OUT_REASON }
            ?.addressedBy?.let(::parseId)
    }

    /**
     * Who wrote the newest message in [messages] when it is a person in a Telegram chat bridged to
     * the room (their UIMessageAnnotation.Sender); null when it is his, or the app's.
     */
    fun bridgedWriter(messages: List<UIMessage>, owner: String = "", names: Map<Uuid, String> = emptyMap()): String? =
        messages.lastOrNull { it.role == MessageRole.USER }
            ?.takeIf(::isOwnerTurn)
            ?.annotations?.filterIsInstance<UIMessageAnnotation.Sender>()?.firstOrNull()
            ?.name?.let { senderLabel(it, owner, names) }?.takeIf { it.isNotEmpty() }

    /**
     * A bridged person's name as the room shows it: with " (Telegram)" after it when it is his name
     * ([owner]) or a member's ([names]), trimmed and case aside, so nobody in the bridged chat reads
     * as him or as a member.
     */
    internal fun senderLabel(raw: String, owner: String, names: Map<Uuid, String>): String {
        val name = safeName(raw)
        if (name.isEmpty()) return name
        val taken = (listOf(owner) + names.values).any { it.trim().equals(name, ignoreCase = true) }
        return if (taken) "$name (Telegram)" else name
    }

    /**
     * A message the owner typed (not one the app wrote to drive a run). A background worker's
     * result rides a user message with no app origin (so its chip shows in a 1:1 chat), but it is
     * the app's report, never his words.
     */
    fun isOwnerTurn(message: UIMessage): Boolean =
        message.role == MessageRole.USER && !message.isSynthetic && message.appOrigin == null &&
            message.parts.none { it is UIMessagePart.SubAgentResult }

    private fun asOwnerTurn(message: UIMessage, owner: String, names: Map<Uuid, String>, byId: Map<Uuid, UIMessage>): UIMessage {
        // A block an older build persisted is not part of what the owner said; the fresh block is
        // attached again on the wire (injectVolatileTail) and would otherwise be escaped and doubled.
        val parts = message.parts.dropWhile { it.isPersistedContextBlock() }
        val replyTo = message.annotations
            .filterIsInstance<UIMessageAnnotation.RoomTurn>()
            .firstNotNullOfOrNull { turn -> turn.addressedBy?.takeIf { turn.reason == REPLY_REASON } }
            ?.let(::parseId)
            ?.let { nameOf(it, names) }
        // Which of her messages he replied to: its start, so a reply to an old line is not read as one to her latest.
        val quote = replyTo?.let { repliedMessage(message, byId.values) }?.toText()?.let(::quoteOf)
        // Someone in a Telegram chat bridged to the room wrote it: their name, never his.
        val from = message.annotations.filterIsInstance<UIMessageAnnotation.Sender>().firstOrNull()
            ?.name?.let { senderLabel(it, owner, names) }?.takeIf { it.isNotEmpty() } ?: owner
        val open = buildString {
            append("<msg from=\"").append(from).append('"')
            if (replyTo != null) append(" reply-to=\"").append(replyTo).append('"')
            if (quote != null) append(" quote=\"").append(quote).append('"')
            if (message.annotations.any { it is UIMessageAnnotation.RoomTurn && it.reason == WHISPER_REASON }) append(" private=\"true\"")
            append(">\n")
        }
        val body = parts.map { part ->
            if (part is UIMessagePart.Text) UIMessagePart.Text(escapeBody(part.text)) else part
        }
        return message.copy(parts = wrap(open, body))
    }

    private fun asPeerTurn(message: UIMessage, name: String): UIMessage? {
        val joined = message.parts.filterIsInstance<UIMessagePart.Text>()
            .map { it.text }
            .filter { it.isNotBlank() }
            .joinToString("\n")
        // A second turn's "CHANGED: …" opening is never read by the others, even on a reply that
        // was stopped (or the app died) before its turn settled and stripped it.
        val text = (if (RoomMindChange.mayCarry(message)) RoomMindChange.withoutMarker(joined, name) else joined).trim()
        val note = toolNote(name, message.parts)
        val attachments = message.parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Image -> part.copy(metadata = null)
                is UIMessagePart.Video -> UIMessagePart.Text("($name attached a video)\n")
                is UIMessagePart.Audio -> UIMessagePart.Text("($name attached audio)\n")
                is UIMessagePart.Document ->
                    UIMessagePart.Text("($name attached a document: ${safeName(part.fileName)})\n")
                else -> null
            }
        }
        if (text.isEmpty() && note == null && attachments.isEmpty()) return null
        val head = buildString {
            append("<msg from=\"").append(name).append("\">\n")
            if (note != null) append(note).append('\n')
            if (text.isNotEmpty()) append(escapeBody(text)).append('\n')
        }
        val parts = if (attachments.isEmpty()) {
            listOf(UIMessagePart.Text("$head</msg>\n"))
        } else {
            listOf(UIMessagePart.Text(head)) + attachments + UIMessagePart.Text("</msg>\n")
        }
        return UIMessage(
            id = message.id,
            role = MessageRole.USER,
            parts = parts,
            createdAt = message.createdAt,
            speakerId = message.speakerId,
            appOrigin = PEER_ORIGIN,
        )
    }

    /** Opening and closing text joined onto the first/last text parts, so a plain message stays one part. */
    private fun wrap(open: String, body: List<UIMessagePart>): List<UIMessagePart> {
        val out = body.toMutableList()
        if (out.firstOrNull() is UIMessagePart.Text) {
            out[0] = UIMessagePart.Text(open + (out[0] as UIMessagePart.Text).text)
        } else {
            out.add(0, UIMessagePart.Text(open))
        }
        val last = out.lastIndex
        val tail = out[last]
        if (tail is UIMessagePart.Text) {
            out[last] = UIMessagePart.Text(tail.text + "\n</msg>\n")
        } else {
            out.add(UIMessagePart.Text("\n</msg>\n"))
        }
        return out
    }

    /**
     * "(Rex used search web ×3, room task)", or null when the turn used no tools. Staying quiet
     * ([ROOM_PASS_TOOL]) is not a tool the others hear about.
     */
    internal fun toolNote(name: String, parts: List<UIMessagePart>): String? {
        val counts = LinkedHashMap<String, Int>()
        parts.forEach { part ->
            val tool = when (part) {
                is UIMessagePart.Tool -> part.toolName.takeIf { it != ROOM_PASS_TOOL }
                is UIMessagePart.ServerTool -> part.toolName
                else -> null
            } ?: return@forEach
            val label = tool.removePrefix("mcp__").replace("__", " ").replace('_', ' ').trim()
            if (label.isNotEmpty()) counts[label] = (counts[label] ?: 0) + 1
        }
        if (counts.isEmpty()) return null
        val list = counts.entries.joinToString(", ") { (label, n) -> if (n > 1) "$label ×$n" else label }
        return "($name used $list)"
    }

    /** Neutralises tags a model could mistake for the room's own framing. */
    internal fun escapeBody(text: String): String = text
        .replace("<msg", "&lt;msg")
        .replace("</msg", "&lt;/msg")
        .replace("<context", "&lt;context")
        .replace("</context", "&lt;/context")

    private fun nameOf(id: Uuid, names: Map<Uuid, String>): String =
        safeName(names[id]?.takeIf { it.isNotBlank() } ?: UNKNOWN_MEMBER)

    private fun safeName(name: String): String = name
        .replace('"', '\'')
        .replace('<', '‹')
        .replace('>', '›')
        .replace('\n', ' ')
        .trim()
        .take(MAX_NAME)

    /** The start of a replied-to message, safe inside an attribute; null when it has no words. */
    private fun quoteOf(text: String): String? {
        val flat = text.replace('"', '\'').replace('<', '‹').replace('>', '›').replace(Regex("\\s+"), " ").trim()
        if (flat.isEmpty()) return null
        return if (flat.length > QUOTE_MAX) flat.take(QUOTE_MAX).trimEnd() + "…" else flat
    }

    private fun parseId(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (notAnId: IllegalArgumentException) {
        null
    }

    private fun isFoldedCopy(message: UIMessage): Boolean =
        message.annotations.any { it is UIMessageAnnotation.RoomTurn && it.reason == "duplicate" }

    private fun isBlank(message: UIMessage): Boolean =
        message.parts.none { it is UIMessagePart.Tool } && message.toText().isBlank()

    private fun UIMessagePart.isPersistedContextBlock(): Boolean =
        this is UIMessagePart.Text && text.startsWith("<context>\n") && text.endsWith("\n</context>\n\n")

    /** `RoomTurn.reason` of an owner message that replies to one member's message. */
    const val REPLY_REASON = "reply"

    /** RoomTurn reason of a whisper and of the answer to it. */
    const val WHISPER_REASON = "whisper"

    /** RoomTurn reason of "Hear X out" (the owner's message, and X's case). */
    const val HEAR_OUT_REASON = "hear_out"

    private const val DEFAULT_OWNER = RoomOwnerName.UNNAMED
    private const val MAX_NAME = 40
    private const val QUOTE_MAX = 60
}
