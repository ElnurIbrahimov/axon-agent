package me.rerere.rikkahub.ui.pages.today

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.CheckCard
import me.rerere.rikkahub.data.ai.memory.belief.CheckCards
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestions
import me.rerere.rikkahub.data.ai.memory.surprise.LastNight
import me.rerere.rikkahub.data.ai.memory.surprise.LastNightCard
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val TAG = "TodayMemoryCards"

/** What the Today memory cards read and answer; [AppMemoryCardSource] is the app's. */
internal interface MemoryCardSource {
    suspend fun check(nowMs: Long): CheckCard?
    suspend fun answerCheck(card: CheckCard, answer: OwnerAnswer, nowMs: Long)
    suspend fun sayDo(nowMs: Long): SayDoQuestion?
    suspend fun answerSayDo(question: SayDoQuestion, choice: SayDoChoice, nowMs: Long)
    suspend fun lastNight(nowMs: Long): LastNightCard?
}

internal class AppMemoryCardSource(
    private val memories: MemoryRepository,
    private val beliefDao: BeliefDao,
    private val sayDoQuestions: SayDoQuestions,
    private val lastNightSummary: LastNight,
) : MemoryCardSource {
    override suspend fun check(nowMs: Long): CheckCard? =
        CheckCards.pending(beliefDao) { id -> memories.getByIds(listOf(id)).isNotEmpty() }

    override suspend fun answerCheck(card: CheckCard, answer: OwnerAnswer, nowMs: Long) {
        CheckCards.answer(memories.beliefs ?: BeliefLedger(beliefDao), beliefDao, card, answer, nowMs)
    }

    override suspend fun sayDo(nowMs: Long): SayDoQuestion? = sayDoQuestions.pending(nowMs)

    override suspend fun answerSayDo(question: SayDoQuestion, choice: SayDoChoice, nowMs: Long) {
        sayDoQuestions.answer(question, choice, nowMs)
    }

    override suspend fun lastNight(nowMs: Long): LastNightCard? = lastNightSummary.summary(nowMs)
}

/** Today's memory cards. Null = not today (none waits, it was answered today, or it is switched off). */
internal data class MemoryCards(
    val check: CheckCard? = null,
    val sayDo: SayDoQuestion? = null,
    val lastNight: LastNightCard? = null,
    /** The weekly one-line link to "How well Axon knows you". */
    val knowsLink: Boolean = false,
    /** Cards shown on five days with no answer: Today asks "Fewer of these?" under them. */
    val askFewer: Set<String> = emptySet(),
)

/**
 * Memory plan Batch 2 - the Today cards "Check this", "Which is true?" and "Last night". Each
 * shows at most once a day: answered or put away, it is gone until tomorrow. Each counts as its
 * own [ProactiveFeedback] source, so "Fewer of these?" turns one off without the others.
 */
internal class TodayMemoryCards(
    private val context: Context,
    private val source: MemoryCardSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(zone).toLocalDate()

    /** True when the card of [cardSource] was answered or put away today. */
    fun doneToday(cardSource: String): Boolean = prefs().getString(KEY_DONE + cardSource, null) == today().toString()

    private fun markDone(cardSource: String) {
        prefs().edit { putString(KEY_DONE + cardSource, today().toString()) }
        ProactiveFeedback.answered(context, cardSource)
    }

    private fun open(cardSource: String): Boolean =
        !ProactiveFeedback.isMuted(context, cardSource) && !doneToday(cardSource)

    /** Today's cards; [sayDoOn] and [surpriseLoopOn] are his switches. A card loaded counts as shown. */
    suspend fun load(sayDoOn: Boolean, surpriseLoopOn: Boolean): MemoryCards {
        val now = clock()
        val check = if (open(ProactiveFeedback.CHECK_THIS)) quietly("check this") { source.check(now) } else null
        val sayDo = if (sayDoOn && open(ProactiveFeedback.SAY_DO)) quietly("which is true") { source.sayDo(now) } else null
        val lastNight = if (surpriseLoopOn && open(ProactiveFeedback.LAST_NIGHT)) {
            quietly("last night") { source.lastNight(now) }
                // Misses only, and a scored day he already put away does not come back the next morning.
                ?.takeIf { it.misses.isNotEmpty() && it.day != prefs().getString(KEY_LAST_NIGHT_DAY, null) }
        } else {
            null
        }
        val shown = listOfNotNull(
            ProactiveFeedback.CHECK_THIS.takeIf { check != null },
            ProactiveFeedback.SAY_DO.takeIf { sayDo != null },
            ProactiveFeedback.LAST_NIGHT.takeIf { lastNight != null },
        )
        shown.forEach { ProactiveFeedback.shown(context, it, today().toString()) }
        return MemoryCards(
            check = check,
            sayDo = sayDo,
            lastNight = lastNight,
            knowsLink = knowsLinkToday(),
            askFewer = shown.filter { ProactiveFeedback.shouldAsk(context, it) }.toSet(),
        )
    }

    /** "True" / "Not true" / "Skip" on the Check this card. */
    suspend fun answerCheck(card: CheckCard, answer: OwnerAnswer) {
        markDone(ProactiveFeedback.CHECK_THIS)
        quietly("check this answer (#${card.memoryId})") { source.answerCheck(card, answer, clock()) }
    }

    /** His pick on the Which is true? card. */
    suspend fun answerSayDo(question: SayDoQuestion, choice: SayDoChoice) {
        markDone(ProactiveFeedback.SAY_DO)
        quietly("which is true answer (#${question.memoryId})") { source.answerSayDo(question, choice, clock()) }
    }

    /** "Got it" on the Last night card: gone for today, and its scored day for good. */
    fun dismissLastNight(card: LastNightCard) {
        markDone(ProactiveFeedback.LAST_NIGHT)
        prefs().edit { putString(KEY_LAST_NIGHT_DAY, card.day) }
    }

    /**
     * The weekly link: shown all day on the day it first shows, then not for a week. Reading it
     * on a new week's first visit starts that week's day.
     */
    private fun knowsLinkToday(): Boolean {
        val today = today()
        val last = prefs().getString(KEY_KNOWS_LINK_DAY, null)?.let { stored ->
            try {
                LocalDate.parse(stored)
            } catch (e: java.time.format.DateTimeParseException) {
                Log.w(TAG, "unreadable link day '$stored'; shown again", e)
                null
            }
        }
        val show = weeklyLinkDue(last, today)
        if (show && last != today) prefs().edit { putString(KEY_KNOWS_LINK_DAY, today.toString()) }
        return show
    }

    private suspend fun <T> quietly(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "today: $what failed", e)
        null
    }

    companion object {
        private const val PREFS = "today_memory_cards"
        private const val KEY_DONE = "done_"
        private const val KEY_KNOWS_LINK_DAY = "knows_link_day"
        private const val KEY_LAST_NIGHT_DAY = "last_night_put_away"

        /** At most this many lines on the Last night card. */
        const val LAST_NIGHT_LINES = 3

        /** Every card source this class owns. */
        val SOURCES = setOf(ProactiveFeedback.CHECK_THIS, ProactiveFeedback.SAY_DO, ProactiveFeedback.LAST_NIGHT)
    }
}

/** The weekly link shows on its day ([last]) and again once a week has passed. */
internal fun weeklyLinkDue(last: LocalDate?, today: LocalDate): Boolean =
    last == null || last == today || !last.plusDays(7).isAfter(today)
