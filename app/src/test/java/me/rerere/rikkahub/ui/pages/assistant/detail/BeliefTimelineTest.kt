package me.rerere.rikkahub.ui.pages.assistant.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** "How I know" as an evidence timeline: which dot a row gets, and the for/against split. */
class BeliefTimelineTest {

    @Test
    fun `evidence for is sage, against is clay, a note is grey`() {
        assertEquals(EvidenceDot.FOR, evidenceDot(1))
        assertEquals(EvidenceDot.FOR, evidenceDot(3))
        assertEquals(EvidenceDot.AGAINST, evidenceDot(-1))
        assertEquals(EvidenceDot.NOTE, evidenceDot(0))
    }

    @Test
    fun `the bar splits by the evidence and hides without any`() {
        assertEquals(0.75f, forShare(support = 3, against = 1)!!, 0.0001f)
        assertEquals(1f, forShare(support = 2, against = 0)!!, 0f)
        assertEquals(0f, forShare(support = 0, against = 2)!!, 0f)
        assertNull(forShare(support = 0, against = 0))
        // Bad counts never draw a bar past its ends.
        assertEquals(1f, forShare(support = 2, against = -5)!!, 0f)
    }
}
