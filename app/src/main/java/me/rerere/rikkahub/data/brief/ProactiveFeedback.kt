package me.rerere.rikkahub.data.brief

import android.content.Context
import androidx.core.content.edit

/**
 * M5 - what the owner does with each thing the app puts in front of them unasked (Today's
 * "How did it go?", yesterday's open loops): shown, acted on, or dismissed. Shown on five days in a
 * row with no answer at all, the app asks "Fewer of these?" once; Yes turns that source off, No
 * starts the count again. Local preferences only.
 */
object ProactiveFeedback {
    const val FOLLOW_UPS = "followups"
    const val YESTERDAY = "yesterday"

    /** Memory plan Batch 2 - Today's "Check this" card (a belief's question for him). */
    const val CHECK_THIS = "check_this"

    /** Memory plan Batch 2 - Today's "Which is true?" card (what he said vs what he did). */
    const val SAY_DO = "say_do"

    /** Memory plan Batch 2 - Today's "Last night" card (what the self-check got wrong). */
    const val LAST_NIGHT = "last_night"

    /** Memory plan Batch 3 - Today's "A new paper may revive an idea" card. */
    const val IDEA_REVIVAL = "idea_revival"

    /** Days shown without an answer before the app asks. */
    const val IGNORES_BEFORE_ASKING = 5

    private const val PREFS = "proactive_feedback"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Counts one day the [source] was shown (a second call the same day does nothing). */
    fun shown(context: Context, source: String, today: String) {
        val p = prefs(context)
        if (p.getString("day_$source", null) == today) return
        p.edit {
            putString("day_$source", today)
            putInt("ignored_$source", p.getInt("ignored_$source", 0) + 1)
        }
    }

    /** The owner answered the [source] (acted or dismissed): the count starts again. */
    fun answered(context: Context, source: String) = prefs(context).edit { putInt("ignored_$source", 0) }

    fun shouldAsk(context: Context, source: String): Boolean =
        !isMuted(context, source) && prefs(context).getInt("ignored_$source", 0) >= IGNORES_BEFORE_ASKING

    fun isMuted(context: Context, source: String): Boolean = prefs(context).getBoolean("muted_$source", false)

    /** Memory plan 2.2 (say-do) - days in a row the [source] was shown with no answer. */
    fun ignoredDays(context: Context, source: String): Int = prefs(context).getInt("ignored_$source", 0)

    /** Memory plan 2.2 (say-do) - the last day (yyyy-MM-dd) the [source] was shown; null = never. */
    fun lastShownDay(context: Context, source: String): String? = prefs(context).getString("day_$source", null)

    /** "Fewer of these?" Yes turns the source off; No starts the count again. */
    fun decide(context: Context, source: String, fewer: Boolean) = prefs(context).edit {
        putBoolean("muted_$source", fewer)
        putInt("ignored_$source", 0)
    }
}
