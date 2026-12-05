package me.rerere.rikkahub.ui.pages.commitments

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import java.time.LocalDate
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Premium batch 2 - how a due date reads ("Overdue · 3 Mar", "Due today", "Tomorrow", "3 Mar"),
 * which commitment the home-screen widget calls next, and the real app icons on cue chips.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentDueTest {

    private val today = LocalDate.of(2026, 11, 23)

    private fun row(id: String, status: String = CommitmentStatus.OPEN, dueAt: Long? = null) = CommitmentEntity(
        id = id,
        text = "promise $id",
        status = status,
        dueAt = dueAt,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `a due date reads as overdue, today, tomorrow or its day`() {
        assertEquals(DueWhen.OVERDUE, dueWhen(today.minusDays(1), today))
        assertEquals(DueWhen.OVERDUE, dueWhen(today.minusYears(1), today))
        assertEquals(DueWhen.TODAY, dueWhen(today, today))
        assertEquals(DueWhen.TOMORROW, dueWhen(today.plusDays(1), today))
        assertEquals(DueWhen.LATER, dueWhen(today.plusDays(2), today))
        assertEquals("New Year's Eve to New Year's Day is still tomorrow", DueWhen.TOMORROW, dueWhen(LocalDate.of(2027, 1, 1), LocalDate.of(2026, 12, 31)))
    }

    @Test
    fun `the widget's next item is the live one due soonest`() {
        val rows = listOf(
            row("undated"),
            row("later", dueAt = 3_000L),
            row("snoozed", status = CommitmentStatus.SNOOZED, dueAt = 2_000L),
            row("done", status = CommitmentStatus.DONE, dueAt = 1_000L),
            row("dropped", status = CommitmentStatus.DROPPED, dueAt = 500L),
        )
        assertEquals("closed rows never come next", "snoozed", CommitmentsVM.nextDue(rows)?.id)
        assertNull("nothing dated, nothing next", CommitmentsVM.nextDue(listOf(row("undated"))))
        assertNull(CommitmentsVM.nextDue(emptyList()))
    }

    @Test
    fun `an app cue chip draws the app's own icon, and keeps its glyph when the app is gone`() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        assertNull(appIconBitmap(pm, "com.example.not.installed"))

        shadowOf(pm).setApplicationIcon("com.google.android.gm", ColorDrawable(Color.RED))
        val icon = appIconBitmap(pm, "com.google.android.gm", sizePx = 48)
        assertNotNull(icon)
        assertEquals(48, icon!!.width)
        assertEquals(48, icon.height)
    }
}
