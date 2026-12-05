package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * A room power armed from the chips above the composer: Everyone · Decide · Whisper · Team task.
 * Not saved: the next send spends it, and it is gone when he leaves the room.
 */
sealed interface RoomComposerMode {
    data object Everyone : RoomComposerMode
    data object Decide : RoomComposerMode
    data class Whisper(val member: Uuid) : RoomComposerMode
    data object TeamTask : RoomComposerMode
}

/** A chip above a room's composer; Whisper asks which member before it arms. */
enum class RoomComposerChip { EVERYONE, DECIDE, WHISPER, TEAM_TASK }

/** One send in a room: the message parts, and the member it is whispered to (null: the whole room). */
data class RoomOutgoing(val parts: List<UIMessagePart>, val whisperTo: Uuid? = null)

/** An armed mode, sent: the same message its typed prefix sends, so there is one send path. */
object RoomComposer {
    /** What the Everyone chip puts before the text: the typed @everyone. */
    const val EVERYONE = "@everyone "

    /**
     * The chips a room offers. Where everyone answers at once, all four (a chat room: Everyone and
     * Whisper); a room that takes turns has no vote, no team task and no whisper in its To-line,
     * so only Everyone.
     */
    fun chips(parallel: Boolean, social: Boolean = false): List<RoomComposerChip> = when {
        !parallel -> listOf(RoomComposerChip.EVERYONE)
        // A chat room has no vote and no team task to start.
        social -> listOf(RoomComposerChip.EVERYONE, RoomComposerChip.WHISPER)
        else -> RoomComposerChip.entries
    }

    /**
     * The text [text] is sent as with [mode] armed: the mode's typed prefix, then the text. A
     * prefix he typed himself stays as text after it: the armed mode wins. A whisper keeps the
     * text as it is (it has no prefix; it goes to its member).
     */
    fun text(mode: RoomComposerMode?, text: String): String = when (mode) {
        null, is RoomComposerMode.Whisper -> text
        RoomComposerMode.Everyone -> EVERYONE + text.trimStart()
        RoomComposerMode.Decide -> RoomDecide.STARTER + text.trimStart()
        RoomComposerMode.TeamTask -> RoomTaskFlow.STARTER + text.trimStart()
    }

    /**
     * [parts] (his text first, then attachments) as sent with [mode] armed: exactly what typing
     * the mode's prefix sends today, and a whisper goes to its member as the To-line's did.
     */
    fun outgoing(mode: RoomComposerMode?, parts: List<UIMessagePart>): RoomOutgoing {
        if (mode == null) return RoomOutgoing(parts)
        if (mode is RoomComposerMode.Whisper) return RoomOutgoing(parts, whisperTo = mode.member)
        val at = parts.indexOfFirst { it is UIMessagePart.Text }
        if (at < 0) return RoomOutgoing(listOf(UIMessagePart.Text(text(mode, ""))) + parts)
        val typed = parts[at] as UIMessagePart.Text
        return RoomOutgoing(parts.toMutableList().apply { set(at, typed.copy(text = text(mode, typed.text))) })
    }
}
