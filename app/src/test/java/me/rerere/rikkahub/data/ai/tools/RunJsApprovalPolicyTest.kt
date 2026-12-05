package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.service.shouldAutoApproveTool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * run_js can ship a stored secret to third-party JS, so it is never eligible for a standing
 * "Always allow" grant - not in the UI button, and (defensively) not honoured by the
 * auto-approve path even if a stale grant exists in DataStore. YOLO and a chat grant do cover
 * it: the owner asked for YOLO to run nearly everything.
 */
class RunJsApprovalPolicyTest {

    @Test
    fun `run_js is never eligible for always-allow`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("run_js"))
    }

    @Test
    fun `run_js stays forbidden in unattended runs`() {
        assertFalse(ToolApprovalDefaults.allowedUnattended("run_js"))
    }

    @Test
    fun `a stale always-allow grant does not approve run_js, but yolo does`() {
        assertFalse(
            "a standing always-allow grant must not approve run_js",
            shouldAutoApproveTool(
                toolName = "run_js",
                yolo = false,
                headless = false,
                allowListedForChat = false,
                alwaysAllowed = true,
                isWorkspaceTool = false,
            ),
        )
        assertTrue(
            "YOLO runs run_js (the owner's choice; only install tools ask under YOLO)",
            shouldAutoApproveTool(
                toolName = "run_js",
                yolo = true,
                headless = false,
                allowListedForChat = false,
                alwaysAllowed = false,
                isWorkspaceTool = false,
            ),
        )
    }
}
