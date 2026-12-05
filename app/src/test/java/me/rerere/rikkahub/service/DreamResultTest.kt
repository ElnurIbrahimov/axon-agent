package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** "Write yesterday's page now" says what happened instead of a button that only greys out. */
class DreamResultTest {

    @Test
    fun `the button hears whether a page was written and if not why`() {
        assertEquals(DreamResult.WRITTEN, dreamResult(listOf(PageOutcome.EMPTY, PageOutcome.WRITTEN), pageStepFailed = false))
        assertEquals(DreamResult.ALREADY, dreamResult(emptyList(), pageStepFailed = false))
        assertEquals(DreamResult.EMPTY, dreamResult(listOf(PageOutcome.EMPTY), pageStepFailed = false))
        assertEquals(DreamResult.NO_MODEL, dreamResult(listOf(PageOutcome.EMPTY, PageOutcome.NO_ANSWER), pageStepFailed = false))
        assertEquals(DreamResult.FAILED, dreamResult(listOf(PageOutcome.UNREADABLE), pageStepFailed = false))
        assertEquals(DreamResult.FAILED, dreamResult(emptyList(), pageStepFailed = true))
    }
}
