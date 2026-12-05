package me.rerere.rikkahub.service

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 1.8. A parked cron approval stores the tool name and the tool's arguments,
 * but the grant handed to the resumed run was keyed on the NAME alone. The resume is a fresh
 * model turn, so it could call the same tool with a different command, path or recipient and
 * have that unseen call execute headlessly under an approval the user granted for something
 * else. The grant is now bound to the canonical signature of (tool, arguments).
 */
@OptIn(ExperimentalUuidApi::class)
class CronApprovalArgumentBindingTest {

    private fun withGrant(block: (Uuid) -> Unit) {
        val conversation = Uuid.random()
        try {
            block(conversation)
        } finally {
            HeadlessConversations.unmark(conversation)
        }
    }

    @Test
    fun `a grant covers exactly the approved arguments`() = withGrant { conversation ->
        HeadlessConversations.grantTool(conversation, "ssh_exec", """{"command":"uptime"}""")

        assertTrue(
            HeadlessConversations.toolGranted(conversation, "ssh_exec", """{"command":"uptime"}"""),
        )
        assertFalse(
            "the same tool with different arguments must not ride the same approval",
            HeadlessConversations.toolGranted(conversation, "ssh_exec", """{"command":"reboot"}"""),
        )
    }

    @Test
    fun `a grant does not cover a different tool`() = withGrant { conversation ->
        HeadlessConversations.grantTool(conversation, "ssh_exec", """{"command":"uptime"}""")
        assertFalse(
            HeadlessConversations.toolGranted(conversation, "shell_execute", """{"command":"uptime"}"""),
        )
    }

    @Test
    fun `key order and whitespace do not affect the match`() = withGrant { conversation ->
        HeadlessConversations.grantTool(
            conversation,
            "send_sms",
            """{"number":"+1","body":"hi"}""",
        )
        assertTrue(
            HeadlessConversations.toolGranted(
                conversation,
                "send_sms",
                """{ "body" : "hi" , "number" : "+1" }""",
            ),
        )
    }

    @Test
    fun `a grant does not leak to another conversation`() = withGrant { conversation ->
        HeadlessConversations.grantTool(conversation, "ssh_exec", """{"command":"uptime"}""")
        assertFalse(
            HeadlessConversations.toolGranted(Uuid.random(), "ssh_exec", """{"command":"uptime"}"""),
        )
    }
}
