package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Test

/** A cut capture names the job and the first unread line, so the rest is not lost. */
class TermuxFullOutputPointerTest {

    @Test
    fun `the pointer resumes at the line after the last one shown`() {
        assertEquals("exec_job_read(job_id=\"ex_1\", from_line=4)", fullOutputPointer("ex_1", "a\nb\nc\npartial"))
        assertEquals("exec_job_read(job_id=\"ex_2\", from_line=1)", fullOutputPointer("ex_2", "no newline yet"))
    }
}
