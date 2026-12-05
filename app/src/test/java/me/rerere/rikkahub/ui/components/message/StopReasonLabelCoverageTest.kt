package me.rerere.rikkahub.ui.components.message

import android.app.Application
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 - the skill checklist for generation-loop hardening ends with: grep every stop
 * reason the loop can write and confirm each has a label, so none silently falls into the generic
 * "stopped early before finishing".
 *
 * That check found `STOP_REASON_CANCELLED` ("cancelled"), which the loop stamps on a
 * user-stopped turn and which had no mapping. This test keeps the set honest: a new stop reason
 * added to the loop without a label fails here instead of quietly showing the wrong sentence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StopReasonLabelCoverageTest {

    /** Every reason the generation loop can stamp on a message today. */
    private val reasons = listOf(
        "turn_budget",
        "token_budget",
        "loop_guard",
        "max_steps",
        "tool_errors",
        "truncated",
        "cancelled",
        "failed",
        "interrupted",
        "filtered",
    )

    @Test
    fun `every stop reason has its own label`() {
        val generic = stopReasonLabelRes("__no_such_reason__")
        reasons.forEach { reason ->
            assertNotEquals(
                "'$reason' has no label and falls back to the generic stop text",
                generic,
                stopReasonLabelRes(reason),
            )
        }
    }

    @Test
    fun `every label resolves to readable text`() {
        val context = RuntimeEnvironment.getApplication()
        reasons.forEach { reason ->
            val text = context.getString(stopReasonLabelRes(reason))
            assertTrue("'$reason' maps to an empty string", text.isNotBlank())
        }
    }

    @Test
    fun `an unknown reason still renders something`() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(context.getString(stopReasonLabelRes("__no_such_reason__")).isNotBlank())
    }
}
