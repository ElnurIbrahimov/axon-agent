package me.rerere.rikkahub.ui.pages.today

import android.text.format.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.ai.memory.belief.CheckCard
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.sync.RestoreTest
import me.rerere.rikkahub.data.sync.safeBackupHealthy
import me.rerere.rikkahub.data.sync.safeBackupOffPhoneStale
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.TimelineKind
import me.rerere.rikkahub.ui.components.ui.DeckSwipe

/*
 * Today as a front page: the pure parts (the date line, the status chips, the swipe deck's cards
 * and answers, and whether the backup needs a word), kept apart from the composables so tests
 * can read them.
 */

/** "Sunday, 23 November" in the phone's own order and words ("11月23日星期日" in Chinese). */
internal fun frontPageDate(date: LocalDate, locale: Locale): String {
    val pattern = DateFormat.getBestDateTimePattern(locale, "EEEEMMMMd")
    return DateTimeFormatter.ofPattern(pattern, locale).format(date)
}

/** The three status chips under the greeting. */
internal data class TodayStatus(
    val due: Int,
    /** At least one due item is past its time. */
    val overdue: Boolean,
    val running: Int,
    /** Memories Axon wrote today. */
    val learned: Int,
)

internal fun todayStatus(
    due: List<CommitmentEntity>?,
    running: List<AgentRun>,
    events: List<TimelineEvent>?,
    nowMs: Long,
): TodayStatus = TodayStatus(
    due = due?.size ?: 0,
    overdue = due.orEmpty().any { (it.dueAt ?: Long.MAX_VALUE) < nowMs },
    running = running.size,
    learned = events.orEmpty().count { it.kind == TimelineKind.MEMORY },
)

/** One card of the Today swipe deck: a "Check this" question or a "Which is true?" pair. */
internal sealed interface TodayDeckCard {
    val key: String

    data class Check(val card: CheckCard) : TodayDeckCard {
        override val key: String get() = "check-${card.memoryId}"
    }

    data class SayDo(val question: SayDoQuestion) : TodayDeckCard {
        override val key: String get() = "saydo-${question.memoryId}-${question.behaviorMemoryId}"
    }
}

/** The deck in page order: Check this first, then Which is true?. */
internal fun todayDeckCards(cards: MemoryCards): List<TodayDeckCard> = listOfNotNull(
    cards.check?.let { TodayDeckCard.Check(it) },
    cards.sayDo?.let { TodayDeckCard.SayDo(it) },
)

/** A swipe on "Check this": right is True, left Not true, up Skip; the same answers as its buttons. */
internal fun checkAnswerFor(swipe: DeckSwipe): OwnerAnswer = when (swipe) {
    DeckSwipe.Right -> OwnerAnswer.TRUE
    DeckSwipe.Left -> OwnerAnswer.NOT_TRUE
    DeckSwipe.Up -> OwnerAnswer.SKIP
}

/**
 * A swipe on "Which is true?": right says what Axon noticed is true ("What I did"), left that
 * his word stands ("What I said"). Up has no meaning here (there is no skip), so null.
 */
internal fun sayDoChoiceFor(swipe: DeckSwipe): SayDoChoice? = when (swipe) {
    DeckSwipe.Right -> SayDoChoice.DID
    DeckSwipe.Left -> SayDoChoice.SAID
    DeckSwipe.Up -> null
}

/**
 * What is wrong with the backups, worst first; null when they are fine and Today says nothing.
 * SAFE_STALE: on and not failing, but no success for three days (or none yet). OFF_PHONE_STALE:
 * the phone copy is fine, but no copy has left the phone for three days.
 */
internal enum class BackupIssue { SAFE_OFF, SAFE_FAILED, SAFE_STALE, RESTORE_FAILED, OFF_PHONE_STALE }

/** The same "backed up" rule as the Backup page's status card ([safeBackupHealthy]). */
internal fun backupIssue(state: TodayBackup, nowMs: Long): BackupIssue? {
    val test = state.restoreTest
    return when {
        !state.safeBackupOn -> BackupIssue.SAFE_OFF
        state.safeBackupError.isNotBlank() -> BackupIssue.SAFE_FAILED
        !safeBackupHealthy(state.safeBackupOn, state.safeBackupError, state.safeBackupLastMs, nowMs) -> BackupIssue.SAFE_STALE
        test != null && !test.ok && test.detail != RestoreTest.SKIPPED_NO_ROOM -> BackupIssue.RESTORE_FAILED
        safeBackupOffPhoneStale(state.safeBackupOn, state.offPhoneLastMs, state.offPhoneSinceMs, nowMs) -> BackupIssue.OFF_PHONE_STALE
        else -> null
    }
}
