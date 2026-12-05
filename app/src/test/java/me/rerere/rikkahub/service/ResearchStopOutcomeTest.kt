package me.rerere.rikkahub.service

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R6.D6: any stop of a background research run posted a partial report into the chat, and the
 * rerun WorkManager scheduled after a network loss started over and posted a second report. Only
 * the owner's Stop ends the run now; a system stop pauses it.
 */
class ResearchStopOutcomeTest {

    @Test
    fun `the owner's stop ends the run, a system stop pauses it`() {
        assertEquals(ResearchStopOutcome.UserStopped, researchStopOutcome(WorkInfo.STOP_REASON_CANCELLED_BY_APP))
        assertEquals(ResearchStopOutcome.UserStopped, researchStopOutcome(WorkInfo.STOP_REASON_USER))
        assertEquals(ResearchStopOutcome.UserStopped, researchStopOutcome(WorkInfo.STOP_REASON_UNKNOWN))
        assertEquals(ResearchStopOutcome.Paused, researchStopOutcome(WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY))
        assertEquals(ResearchStopOutcome.Paused, researchStopOutcome(WorkInfo.STOP_REASON_TIMEOUT))
        assertEquals(ResearchStopOutcome.Paused, researchStopOutcome(WorkInfo.STOP_REASON_SYSTEM_PROCESSING))
    }
}
