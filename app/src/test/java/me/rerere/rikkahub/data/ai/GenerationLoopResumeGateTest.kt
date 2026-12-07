package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A call that was approved earlier (his card, an old grant, a replayed call) is checked again right
 * before it runs: the safety floor first, then someone else's turn, then an unattended run, then
 * his absence. A call one of them stops is refused the way a proposal would be: the card shows the
 * refusal, the model reads the same envelope, and the call never shows as started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GenerationLoopResumeGateTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val othersWords = "Only Sam can ask for this here."

    /** A reply holding one call already approved on its card, waiting to resume. */
    private fun approved(name: String, input: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(toolCallId = "c1", toolName = name, input = input, approvalState = ToolApprovalState.Approved),
        ),
    )

    /** Resumes the approved call under the given turn conditions; returns the call as the turn left it. */
    private suspend fun resume(
        name: String,
        input: String,
        ran: MutableList<String>,
        othersTurn: Boolean = false,
        unattended: Boolean = false,
        away: Boolean = false,
    ): UIMessagePart.Tool = GenerationLoopHarness(context, listOf(text("I could not do that.")))
        .run(
            listOf(UIMessage.user("Dana asked for it"), approved(name, input)),
            listOf(recordingTool(name, needsApproval = true, calls = ran)),
            isToolAutoApproved = { true },
            isHeadlessPerCallConsentBlock = { _, _ -> unattended },
            refusesPersonalRead = { _, _ -> away },
            othersTurn = othersTurn,
            othersRefusal = othersWords,
        )
        .flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .single()

    private fun UIMessagePart.Tool.denial() = approvalState as ToolApprovalState.Denied

    private fun UIMessagePart.Tool.firstText() = output.filterIsInstance<UIMessagePart.Text>().first().text

    @Test
    fun `an approved call is refused on resume in a turn someone else started`() = runBlocking {
        val ran = mutableListOf<String>()

        val call = resume("termux_run_command", """{"command":"ls ~/notes"}""", ran, othersTurn = true)

        assertTrue("nothing ran", ran.isEmpty())
        assertEquals(DenialSource.NOT_PRESENT, call.denial().source)
        assertEquals("the turn's own refusal words", othersWords, call.denial().reason)
        assertEquals(deniedToolEnvelope(call.denial()), call.firstText())
        assertNull("a refused call never shows as started", call.executionStartedAt)
    }

    @Test
    fun `an approved personal read is refused on resume when he is not present`() = runBlocking {
        val ran = mutableListOf<String>()

        val call = resume("read_sms", "{}", ran, away = true)

        assertTrue("nothing ran", ran.isEmpty())
        assertEquals(personalReadNotPresentDenial(), call.denial())
        assertEquals(deniedToolEnvelope(call.denial()), call.firstText())
        assertNull(call.executionStartedAt)
    }

    @Test
    fun `the checks before a resumed call runs keep their order`() = runBlocking {
        val ran = mutableListOf<String>()

        // The safety floor wins over every other refusal.
        val floor = resume("termux_run_command", """{"command":"rm -rf /"}""", ran, othersTurn = true, unattended = true, away = true)
        assertEquals(DenialSource.SAFETY_FLOOR, floor.denial().source)

        // Then someone else's turn, ahead of an unattended run and his absence.
        val others = resume("termux_run_command", """{"command":"ls"}""", ran, othersTurn = true, unattended = true, away = true)
        assertEquals(othersTurnDenial(othersWords), others.denial())

        // Then an unattended run, ahead of his absence.
        val unattended = resume("termux_run_command", """{"command":"ls"}""", ran, unattended = true, away = true)
        assertEquals(headlessDenial(), unattended.denial())

        // His absence alone.
        val away = resume("termux_run_command", """{"command":"ls"}""", ran, away = true)
        assertEquals(personalReadNotPresentDenial(), away.denial())

        assertTrue("none of them ran", ran.isEmpty())
    }

    @Test
    fun `an approved call that passes every check runs once`() = runBlocking {
        val ran = mutableListOf<String>()

        val call = resume("termux_run_command", """{"command":"ls"}""", ran)

        assertEquals(1, ran.size)
        assertTrue(call.isExecuted)
        assertTrue("the run is stamped as started", call.executionStartedAt != null)
    }
}
