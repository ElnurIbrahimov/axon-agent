package me.rerere.rikkahub.ui.pages.today

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevival
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevivalCard
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus
import me.rerere.rikkahub.data.brief.ProactiveFeedback

private const val TAG = "TodayIdeaCard"

/** What the Today idea-revival card reads and answers; [AppIdeaCardSource] is the app's. */
internal interface IdeaCardSource {
    /**
     * The card waiting today. Handing it out marks its hit seen: the same card all of that day,
     * never on a later one ([IdeaRevival.pendingCard]).
     */
    suspend fun pending(nowMs: Long): IdeaRevivalCard?

    /** The idea is active again. */
    suspend fun revive(card: IdeaRevivalCard)
}

internal class AppIdeaCardSource(
    private val revival: IdeaRevival,
    private val ideas: IdeaMemory,
) : IdeaCardSource {
    override suspend fun pending(nowMs: Long): IdeaRevivalCard? = revival.pendingCard(nowMs)

    override suspend fun revive(card: IdeaRevivalCard) {
        ideas.setStatus(card.memoryId, IdeaStatus.ACTIVE, null, null)
    }
}

/** Today's idea card; [askFewer] = shown on five days with no answer, so "Fewer of these?" goes under it. */
internal data class IdeaCardState(val card: IdeaRevivalCard? = null, val askFewer: Boolean = false)

/**
 * Memory plan Batch 3 - "A new paper may revive an idea": at most once a day. Its hit is marked
 * seen when it is first shown, so it never returns on a later day; Revive or Dismiss puts it away
 * for the rest of today too. Open report counts as an answer and leaves the card up. Its own
 * [ProactiveFeedback] source, so "Fewer of these?" turns only it off.
 */
internal class TodayIdeaCard(
    private val context: Context,
    private val source: IdeaCardSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate()

    /** True when the card was revived or dismissed today. */
    fun doneToday(): Boolean = prefs().getString(KEY_DONE_DAY, null) == today().toString()

    /** Today's card, if one waits; a card loaded counts as shown. */
    suspend fun load(): IdeaCardState {
        if (ProactiveFeedback.isMuted(context, SOURCE) || doneToday()) return IdeaCardState()
        val card = quietly("pending card") { source.pending(clock()) } ?: return IdeaCardState()
        ProactiveFeedback.shown(context, SOURCE, today().toString())
        return IdeaCardState(card = card, askFewer = ProactiveFeedback.shouldAsk(context, SOURCE))
    }

    /** "Dismiss": gone for today (its hit was marked seen when it was shown). */
    fun dismiss() = markDone()

    /** "Revive": the idea is active again and the card gone for today. */
    suspend fun revive(card: IdeaRevivalCard) {
        markDone()
        quietly("revive (#${card.memoryId})") { source.revive(card) }
    }

    /** "Open report": an answer (the count starts again); the card stays for Revive or Dismiss. */
    fun opened() = ProactiveFeedback.answered(context, SOURCE)

    private fun markDone() {
        prefs().edit { putString(KEY_DONE_DAY, today().toString()) }
        ProactiveFeedback.answered(context, SOURCE)
    }

    private suspend fun <T> quietly(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "today: idea revival $what failed", e)
        null
    }

    companion object {
        private const val PREFS = "today_idea_card"
        private const val KEY_DONE_DAY = "done_day"

        const val SOURCE = ProactiveFeedback.IDEA_REVIVAL
    }
}
