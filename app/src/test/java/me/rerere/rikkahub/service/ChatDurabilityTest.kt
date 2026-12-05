package me.rerere.rikkahub.service

import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 01-F2..F7 - chat durability residuals: the boot sweep finds wedged conversations
 * by query and evicts what it hydrated, the stop repair survives a dead caller scope, the
 * mid-execute breadcrumb covers Auto tools, and completion/approval notifications are
 * per-conversation.
 */
class ChatDurabilityTest {

    // Built from code points so no escape sequences are involved; the pins normalize the
    // checkout's line endings to LF before matching multi-line source text.
    private val crlf = Character.toString(13) + Character.toString(10)
    private val lf = Character.toString(10)

    private fun svc(): String =
        File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n").replace(crlf, lf)

    private fun approval(): String =
        File("src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt")
            .readText().replace("\r\n", "\n").replace(crlf, lf)

    private fun notifications(): String =
        File("src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt")
            .readText().replace("\r\n", "\n").replace(crlf, lf)

    @Test
    fun `the pending marker matches the real serialization`() {
        // deep-10 01-F2 - the boot sweep query depends on this exact substring; a serializer
        // change (discriminator, presence of defaults) must fail here, not silently in prod.
        val tool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "demo",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
        )
        val encoded = JsonInstant.encodeToString(UIMessagePart.Tool.serializer(), tool)
        assertTrue(
            "boot-sweep marker drifted from the serializer output: $encoded",
            encoded.contains(PENDING_TOOL_JSON_MARKER),
        )
    }

    @Test
    fun `boot sweep is query-based and evicts what it hydrated`() {
        val svc = svc()
        // I8.4 - the boot sweep moved to ChatApprovalController.
        val approval = approval()
        assertTrue(approval.contains("conversationRepo.getConversationIdsWithPendingTool(PENDING_TOOL_JSON_MARKER)"))
        // A conversation already live in this process is skipped (its pending approval may be a
        // card or a Telegram keyboard waiting for a tap); a session the sweep created is evicted.
        assertTrue(approval.contains("if (service.sessions.containsKey(conversationId)) continue"))
        assertTrue(approval.contains("removeSession(conversationId)"))
        assertFalse(
            "the newest-N scan must be gone (01-F2)",
            approval.contains("getRecentConversations(assistant.id"),
        )
        val dao = File("src/main/java/me/rerere/rikkahub/data/db/dao/MessageNodeDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("conversationIdsWithPendingTool(pendingMarker: String)"))
        assertTrue(dao.contains("MAX(m2.node_index)"))
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("getConversationIdsWithPendingTool(pendingMarker: String)"))
    }

    @Test
    fun `the stop repair survives a dead caller scope`() {
        val svc = svc()
        // joinThenRepair runs the repair under NonCancellable (StopJoinTest drives it).
        assertTrue(svc.contains("joinThenRepair(jobs, STOP_JOIN_TIMEOUT_MS, appScope) {\n            approval.repairPendingTools(conversationId)"))
        assertTrue(approval().contains("internal suspend fun repairPendingTools(conversationId: Uuid)"))
    }

    @Test
    fun `the mid-execute breadcrumb covers auto tools`() {
        val svc = svc()
        assertFalse(
            "the Approved-only gate must be gone (01-F4)",
            svc.contains("p.output.isEmpty() &&\n                                p.approvalState is ToolApprovalState.Approved"),
        )
        assertTrue(svc.contains("p.executionStartedAt != null &&\n                                p.output.isEmpty()"))
    }

    @Test
    fun `completion and approval notifications are per-conversation`() {
        // I8.1 - the notification cluster moved to ChatNotificationController; the pin
        // follows the code (both files keep the shared-id regression guard).
        val ctrl = notifications()
        assertFalse("the shared id 1 must be gone (01-F5)", svc().contains("notificationId = 1,"))
        assertFalse("the shared id 1 must be gone (01-F5)", ctrl.contains("notificationId = 1,"))
        assertTrue(ctrl.contains("notificationId = getGenerationDoneNotificationId(conversationId)"))
        assertTrue(ctrl.contains("notificationId = getToolApprovalNotificationId(conversationId),"))
        assertEquals(2, Regex("notificationSequenceFor\\(conversationId\\) \\+ 20000").findAll(ctrl).count())
    }
}
