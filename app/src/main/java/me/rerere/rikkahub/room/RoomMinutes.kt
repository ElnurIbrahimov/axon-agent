package me.rerere.rikkahub.room

import kotlinx.serialization.Serializable

/** Today's minutes of a room (shown on the Today page): what was decided and what is open. */
@Serializable
data class RoomMinutes(
    /** ISO date the minutes are for. */
    val day: String,
    val text: String,
    val atMs: Long = 0,
)

/** The pure part of room minutes and the morning standup. */
object RoomDaily {

    /** `appOrigin` of the app's standup message in a room (hidden in the chat). */
    const val STANDUP_ORIGIN = "room_standup"

    /** What the standup asks; the members' cue says the rest. */
    const val STANDUP_TEXT = "Morning standup."

    /** Hours after its start a missed standup still runs (a phone off at 8 runs it by 12). */
    const val STANDUP_WINDOW_HOURS = 4

    /**
     * The room standing a member's turn shows: only the last round's ([RoomConfig.lastRound]), in a
     * work room, and never in someone else's turn. In a room bridged to someone else's chat every
     * turn is someone else's, so the standing serves only his own rooms; a standing written by an
     * older build there, or built on one about a standup, never reaches them.
     */
    fun standingForTurn(config: RoomConfig, social: Boolean, othersTurn: Boolean): String {
        if (othersTurn || social) return ""
        return config.standing
            ?.takeIf { it.anchorId != null && it.anchorId == config.lastRound?.anchorId }
            ?.renderForCue().orEmpty()
    }

    /** Whether a room's standup is due now. */
    fun standupDue(config: RoomConfig, hourNow: Int, today: String): Boolean {
        val at = config.standupHour ?: return false
        return config.lastStandupDay != today && hourNow >= at && hourNow < at + STANDUP_WINDOW_HOURS
    }

    /**
     * How long one standup pass waits for a room's round, [elapsedMs] into the pass: up to 6 min,
     * never past 9 min in total (WorkManager stops the worker at 10). Null once 3 min have gone:
     * no new room starts, and the next hourly pass picks it up.
     */
    fun standupWaitMs(elapsedMs: Long): Long? {
        if (elapsedMs > STANDUP_START_WITHIN_MS) return null
        return minOf(STANDUP_ROUND_WAIT_MS, STANDUP_PASS_MS - elapsedMs)
    }

    private const val STANDUP_START_WITHIN_MS = 3 * 60_000L
    private const val STANDUP_ROUND_WAIT_MS = 6 * 60_000L
    private const val STANDUP_PASS_MS = 9 * 60_000L

    fun minutesPrompt(ownerName: String, transcript: String, openItems: List<String>): String = buildString {
        val owner = RoomOwnerName.label(ownerName)
        append("Below is today's group chat between ").append(owner)
        append(" and their AI agents. Write today's minutes for ").append(owner).append(":\n")
        append("- \"Decided: …\" for each decision (who proposed it),\n")
        append("- \"Open: … (who)\" for each open item or question,\n")
        append("- at most 5 lines in total, in the language of the chat, no intro, no outro.\n")
        append("If nothing was decided or left open, write one line saying what was talked about.\n\n")
        if (openItems.isNotEmpty()) {
            append("Board items still open:\n").append(openItems.joinToString("\n")).append("\n\n")
        }
        append("Chat:\n").append(transcript)
    }

    const val TRANSCRIPT_MAX = 8_000
    const val MINUTES_MAX = 700
}
