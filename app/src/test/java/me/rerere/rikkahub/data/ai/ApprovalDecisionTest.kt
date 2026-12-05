package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.ToolApprovalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L10-1 - the approval gate as behaviour.
 *
 * Before this test the only "coverage" was a source pin asserting that GenerationLoop.kt
 * contains the substring `isHeadlessPerCallConsentBlock(tool.toolName)`. Deleting the whole
 * Pending arm kept every gate green - which is how `memory_tool` shipped ungated.
 */
class ApprovalDecisionTest {

    private fun decide(
        state: ToolApprovalState = ToolApprovalState.Auto,
        hardline: String? = null,
        headless: Boolean = false,
        needsApproval: Boolean = false,
        autoApproved: Boolean = false,
    ): ToolApprovalState = runBlocking {
        decideApprovalState(
            approvalState = state,
            hardlineReason = hardline,
            headlessBlocked = headless,
            needsApproval = needsApproval,
            isAutoApproved = { autoApproved },
        )
    }

    @Test
    fun `the hardline floor denies before anything else`() {
        val decision = decide(hardline = "rm -rf /", autoApproved = true)
        assertTrue(decision is ToolApprovalState.Denied)
        assertTrue((decision as ToolApprovalState.Denied).reason.contains("hardline"))
    }

    @Test
    fun `an unattended run denies a tool that needs a live channel`() {
        val decision = decide(headless = true, needsApproval = true, autoApproved = true)
        assertTrue(decision is ToolApprovalState.Denied)
        assertTrue((decision as ToolApprovalState.Denied).reason.contains("unattended"))
    }

    @Test
    fun `hardline wins over the headless denial`() {
        val decision = decide(hardline = "mkfs", headless = true)
        assertTrue((decision as ToolApprovalState.Denied).reason.contains("hardline"))
    }

    @Test
    fun `a tool that asks for approval becomes Pending`() {
        assertEquals(
            ToolApprovalState.Pending,
            decide(needsApproval = true, autoApproved = false),
        )
    }

    @Test
    fun `a fresh auto-approval keeps the tool runnable`() {
        assertEquals(
            ToolApprovalState.Auto,
            decide(needsApproval = true, autoApproved = true),
        )
    }

    @Test
    fun `a tool that does not ask for approval stays Auto`() {
        assertEquals(ToolApprovalState.Auto, decide(needsApproval = false))
    }

    @Test
    fun `a Pending message keeps waiting and never re-decides`() {
        assertEquals(ToolApprovalState.Pending, decide(state = ToolApprovalState.Pending))
        assertEquals(
            ToolApprovalState.Pending,
            decide(state = ToolApprovalState.Pending, headless = true, hardline = "rm -rf /"),
        )
    }

    @Test
    fun `resolved states pass through untouched`() {
        assertEquals(ToolApprovalState.Approved, decide(state = ToolApprovalState.Approved, hardline = "x"))
        assertEquals(
            ToolApprovalState.Denied("user said no"),
            decide(state = ToolApprovalState.Denied("user said no"), needsApproval = true),
        )
        assertEquals(
            ToolApprovalState.Answered("yes"),
            decide(state = ToolApprovalState.Answered("yes")),
        )
    }

    @Test
    fun `the auto-approval lookup is only consulted when the tool asks`() {
        var consulted = false
        runBlocking {
            decideApprovalState(
                approvalState = ToolApprovalState.Auto,
                hardlineReason = null,
                headlessBlocked = false,
                needsApproval = false,
                isAutoApproved = { consulted = true; true },
            )
        }
        assertEquals(false, consulted)
    }
}
