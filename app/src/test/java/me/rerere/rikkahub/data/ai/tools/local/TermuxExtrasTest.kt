package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Test

/** The setup check names exactly the commands the newer Termux features need but cannot find. */
class TermuxExtrasTest {

    @Test
    fun `missing commands are read from the check's output`() {
        assertEquals(listOf("tmux", "am"), TermuxIntegration.parseMissingExtras("missing=tmux\nmissing=am\n"))
        assertEquals(emptyList<String>(), TermuxIntegration.parseMissingExtras(""))
    }
}
