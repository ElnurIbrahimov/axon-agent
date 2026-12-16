package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Approval-floor gaps found in the 2026-11-06 review, as behaviour of the policy itself. */
class ApprovalFloorReviewTest {

    @Test
    fun `every chat-scope-only tool actually asks`() {
        // get_location was listed as personal data that may only be granted per chat, yet it
        // never prompted at all (READ_ONLY), so precise GPS went to the model silently.
        // Workspace tools are the exception by design: each workspace's own per-tool switch decides.
        val silent = ToolApprovalDefaults.CHAT_SCOPE_ONLY
            .filterNot { it.startsWith("workspace_") }
            .filterNot(ToolApprovalDefaults::requiresApproval)
        assertTrue("these never prompt: $silent", silent.isEmpty())
    }

    @Test
    fun `delegating to a sub-agent cannot be granted forever`() {
        // A standing grant on dispatch let a headless child (which auto-approves reads that ask
        // in chat) read files with no prompt on every later turn.
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("subagent_dispatch"))
    }

    @Test
    fun `B7 - subagent_dispatch keeps every floor now that it also hands out board items`() {
        // room_delegate left; its job is subagent_dispatch's task_id, which adds no grant.
        assertTrue(ToolApprovalDefaults.requiresApproval("subagent_dispatch"))
        assertFalse(ToolApprovalDefaults.allowedUnattended("subagent_dispatch"))
        assertTrue("subagent_dispatch" in ToolApprovalDefaults.CHAT_SCOPE_ONLY)
        assertTrue("subagent_dispatch" in ToolApprovalDefaults.UNATTENDED_FORBIDDEN)
        assertTrue("subagent_dispatch" in OutwardActions.LASTING)
        assertTrue(ToolPolicyClass.PRIVILEGED == TOOL_POLICY_CLASSES["subagent_dispatch"])
        assertFalse("room_delegate" in TOOL_POLICY_CLASSES)
        assertTrue("the surface shrank by one", ToolSurfaceBudget.MAX_REGISTERED_TOOLS == 245)
    }

    @Test
    fun `the owner's own request is consent only where the floor says so, with a reason`() {
        // Batch 4 Team: "@Scout ..." naming his own roster agent in his own message is his consent
        // to that one dispatch, like "Remember X" is to one memory. The exemption is explicit and
        // reasoned here, and it widens nothing else: the dispatch still asks every other time,
        // is never granted forever and never runs unattended.
        assertTrue(ToolApprovalDefaults.OWNER_REQUEST_CONSENT.keys == setOf("memory_tool", "subagent_dispatch"))
        assertTrue(ToolApprovalDefaults.OWNER_REQUEST_CONSENT.values.all { it.isNotBlank() })
        assertTrue(ToolApprovalDefaults.requiresApproval("subagent_dispatch"))
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("subagent_dispatch"))
        assertFalse(ToolApprovalDefaults.allowedUnattended("subagent_dispatch"))
        assertTrue("subagent_dispatch" in ToolApprovalDefaults.CHAT_SCOPE_ONLY)
    }

    @Test
    fun `saving an ssh host cannot be granted forever`() {
        // An injected call could repoint a saved name at an attacker's server.
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("save_ssh_host"))
    }

    @Test
    fun `the safety floor reads ssh stdin too`() {
        // The tool's own description recommends stdin for input, so command="sh" with the
        // payload in stdin is ordinary use, not obfuscation.
        assertNotNull(HardlineCommandGuard.checkTool("ssh_exec", """{"command":"sh","stdin":"rm -rf /"}"""))
        assertNotNull(HardlineCommandGuard.checkTool("ssh_exec_saved", """{"name":"x","command":"bash","stdin":"mkfs.ext4 /dev/sda"}"""))
    }
}
