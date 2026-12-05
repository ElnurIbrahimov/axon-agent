package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Test

/** Long code blocks fold even with auto-collapse off; with it on they fold early as before. */
class CodeBlockFoldTest {

    @Test
    fun `a block folds past its limit, which depends on the auto-collapse setting`() {
        assertEquals(10, codeFoldLimit(autoCollapse = true))
        assertEquals(40, codeFoldLimit(autoCollapse = false))
    }
}
