package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.MEMORY_REVISION_REASONS
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Memory plan 1.1 - the history says why a row changed. "review", "insight" and "merge+trim" used
 * to fall back to "Edited", so a weekly check-up, a nightly rewrite and a trimmed merge all read
 * as if he had edited the row himself.
 */
class MemoryRevisionReasonLabelTest {

    /** Every reason a stored revision can carry: the head-row set plus the delete path's own. */
    private val reasons = MEMORY_REVISION_REASONS + "delete"

    @Test
    fun `every reason has its own label`() {
        val labels = reasons.associateWith { memoryRevisionReasonLabel(it) }
        val shared = labels.entries.groupBy({ it.value }, { it.key }).values.filter { it.size > 1 }
        assertEquals("reasons sharing one label: $shared", emptyList<List<String>>(), shared)
    }

    @Test
    fun `only edit and unknown reasons read as Edited`() {
        assertEquals(R.string.memory_history_reason_edit, memoryRevisionReasonLabel("edit"))
        assertEquals(R.string.memory_history_reason_edit, memoryRevisionReasonLabel("something-new"))
        val fallbacks = (reasons - "edit").filter { memoryRevisionReasonLabel(it) == R.string.memory_history_reason_edit }
        assertEquals(emptyList<String>(), fallbacks)
    }

    @Test
    fun `the new reasons map to their own strings`() {
        assertEquals(R.string.memory_history_reason_review, memoryRevisionReasonLabel("review"))
        assertEquals(R.string.memory_history_reason_insight, memoryRevisionReasonLabel("insight"))
        assertEquals(R.string.memory_history_reason_merge_trim, memoryRevisionReasonLabel("merge+trim"))
    }

    @Test
    fun `the daily profile's rewrite says so, not Edited`() {
        // Kept as written, not coerced to "edit" on the way in.
        assertEquals(true, "synthesis" in MEMORY_REVISION_REASONS)
        assertEquals(R.string.memory_history_reason_synthesis, memoryRevisionReasonLabel("synthesis"))
    }
}
