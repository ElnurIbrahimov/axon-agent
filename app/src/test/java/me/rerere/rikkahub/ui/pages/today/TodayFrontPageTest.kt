package me.rerere.rikkahub.ui.pages.today

import android.app.Application
import java.time.LocalDate
import java.util.Locale
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.belief.CheckCard
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.sync.RestoreTest
import me.rerere.rikkahub.data.sync.SAFE_BACKUP_STALE_MS
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.TimelineKind
import me.rerere.rikkahub.data.timeline.TimelineTarget
import me.rerere.rikkahub.ui.components.ui.DeckSwipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Today as a front page: the date line, the chips, the swipe deck's answers and the backup word. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayFrontPageTest {

    private val check = CheckCard(memoryId = 7, question = "You moved to Tbilisi?", atMs = 0L)
    private val sayDo = SayDoQuestion(
        memoryId = 3,
        behaviorMemoryId = 9,
        dimension = "length",
        said = "short replies",
        did = "reads long ones (8 of 10)",
        k = 8,
        n = 10,
    )

    @Test
    fun `the date line names the weekday, the day and the month in the phone's order`() {
        val day = LocalDate.of(2026, 11, 22) // a Sunday
        val uk = frontPageDate(day, Locale.UK)
        assertTrue(uk, uk.contains("Sunday") && uk.contains("22") && uk.contains("November"))
        assertTrue(uk, uk.indexOf("22") < uk.indexOf("November"))
        val us = frontPageDate(day, Locale.US)
        assertTrue(us, us.indexOf("November") < us.indexOf("22"))
        assertFalse("no year on the front page: $us", us.contains("2026"))
    }

    @Test
    fun `the hub title is the tab on show`() {
        assertEquals(R.string.today_title, hubTitle(HubTab.Today))
        assertEquals(R.string.timeline_title, hubTitle(HubTab.Timeline))
        assertEquals(R.string.hub_tab_runs, hubTitle(HubTab.Runs))
    }

    @Test
    fun `the deck holds Check this first, then Which is true`() {
        val deck = todayDeckCards(MemoryCards(check = check, sayDo = sayDo))
        assertEquals(listOf(TodayDeckCard.Check(check), TodayDeckCard.SayDo(sayDo)), deck)
        assertEquals(2, deck.map { it.key }.toSet().size)
        assertEquals(listOf(TodayDeckCard.SayDo(sayDo)), todayDeckCards(MemoryCards(sayDo = sayDo)))
        assertTrue(todayDeckCards(MemoryCards()).isEmpty())
    }

    @Test
    fun `a swipe gives the same answers as the buttons`() {
        assertEquals(OwnerAnswer.TRUE, checkAnswerFor(DeckSwipe.Right))
        assertEquals(OwnerAnswer.NOT_TRUE, checkAnswerFor(DeckSwipe.Left))
        assertEquals(OwnerAnswer.SKIP, checkAnswerFor(DeckSwipe.Up))
        assertEquals(SayDoChoice.DID, sayDoChoiceFor(DeckSwipe.Right))
        assertEquals(SayDoChoice.SAID, sayDoChoiceFor(DeckSwipe.Left))
        assertNull(sayDoChoiceFor(DeckSwipe.Up))
    }

    private val day = 24L * 60 * 60 * 1000
    private val now = 100L * day

    private fun backup(
        on: Boolean = true,
        error: String = "",
        test: RestoreTest.Outcome? = null,
        lastMs: Long = now - 60 * 60 * 1000,
        offPhoneLastMs: Long = now - 60 * 60 * 1000,
        offPhoneSinceMs: Long = now - 30 * day,
    ) = TodayBackup(
        safeBackupOn = on,
        safeBackupLastMs = lastMs,
        safeBackupError = error,
        snapshotOn = false,
        snapshotLastMs = 0L,
        restoreTest = test,
        offPhoneLastMs = offPhoneLastMs,
        offPhoneSinceMs = offPhoneSinceMs,
    )

    @Test
    fun `the backup shows only when something is wrong`() {
        assertNull(backupIssue(backup(), now))
        assertNull(backupIssue(backup(test = RestoreTest.Outcome(1L, true, 4, "a.zip")), now))
        assertEquals(BackupIssue.SAFE_OFF, backupIssue(backup(on = false), now))
        assertEquals(BackupIssue.SAFE_FAILED, backupIssue(backup(error = "no folder"), now))
        assertEquals(
            BackupIssue.RESTORE_FAILED,
            backupIssue(backup(test = RestoreTest.Outcome(1L, false, 0, "a.zip", "the snapshot holds no database")), now),
        )
        // A test skipped for lack of room is not a failure.
        assertNull(backupIssue(backup(test = RestoreTest.Outcome(1L, false, -1, "a.zip", RestoreTest.SKIPPED_NO_ROOM)), now))
    }

    @Test
    fun `a daily backup with no success for three days, or none yet, is stale`() {
        assertEquals("none yet", BackupIssue.SAFE_STALE, backupIssue(backup(lastMs = 0L), now))
        assertEquals(BackupIssue.SAFE_STALE, backupIssue(backup(lastMs = now - SAFE_BACKUP_STALE_MS), now))
        assertNull(backupIssue(backup(lastMs = now - SAFE_BACKUP_STALE_MS + 1), now))
        // Off or failing is said first.
        assertEquals(BackupIssue.SAFE_OFF, backupIssue(backup(on = false, lastMs = 0L), now))
        assertEquals(BackupIssue.SAFE_FAILED, backupIssue(backup(error = "Lost access to the backup folder.", lastMs = 0L), now))
    }

    @Test
    fun `Today says so after three days without a copy off the phone`() {
        assertEquals(BackupIssue.OFF_PHONE_STALE, backupIssue(backup(offPhoneLastMs = now - SAFE_BACKUP_STALE_MS), now))
        assertNull(backupIssue(backup(offPhoneLastMs = now - SAFE_BACKUP_STALE_MS + 1), now))
        // None ever left: counted from the first try, and nothing before the first try.
        assertEquals(
            BackupIssue.OFF_PHONE_STALE,
            backupIssue(backup(offPhoneLastMs = 0L, offPhoneSinceMs = now - SAFE_BACKUP_STALE_MS), now),
        )
        assertNull(backupIssue(backup(offPhoneLastMs = 0L, offPhoneSinceMs = now - day), now))
        assertNull("right after the update, before the first try", backupIssue(backup(offPhoneLastMs = 0L, offPhoneSinceMs = 0L), now))
        // The phone copy's own trouble comes first.
        assertEquals(BackupIssue.SAFE_STALE, backupIssue(backup(lastMs = 0L, offPhoneLastMs = 0L), now))
    }

    private fun commitment(id: String, dueAt: Long?) =
        CommitmentEntity(id = id, text = id, status = "open", dueAt = dueAt, createdAt = 0L, updatedAt = 0L)

    private fun event(id: String, kind: TimelineKind) =
        TimelineEvent(id = id, kind = kind, title = id, snippet = "", timestampMs = 0L, target = TimelineTarget.Memory)

    @Test
    fun `the chips count what is due, what is late and what was learned`() {
        val now = 1_000L
        val status = todayStatus(
            due = listOf(commitment("a", 500L), commitment("b", 2_000L)),
            running = emptyList(),
            events = listOf(event("m1", TimelineKind.MEMORY), event("c1", TimelineKind.CHAT), event("m2", TimelineKind.MEMORY)),
            nowMs = now,
        )
        assertEquals(TodayStatus(due = 2, overdue = true, running = 0, learned = 2), status)
        // Before the first load: zeros, not a crash.
        assertEquals(TodayStatus(0, false, 0, 0), todayStatus(due = null, running = emptyList(), events = null, nowMs = now))
        assertFalse(todayStatus(listOf(commitment("c", 2_000L)), emptyList(), emptyList(), now).overdue)
    }
}
