package me.rerere.rikkahub.service

import java.io.File
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 wiring pins: 8.2 requeue-on-stop, 8.3 boot repair sweep, 8.4 session-aware
 * conversation move, 8.6 mark-before-execute in rerunTool. Logic-level checks run
 * against the real functions; cross-file wiring is pinned by source scan (the execute
 * paths need a live service + Android runtime).
 */
class Phase8WiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    private fun chatServiceSrc(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")

    // ---- 8.3 logic: pending-tool detection ----

    @Test
    fun `hasPendingToolPart matches only pending unexecuted tools`() {
        val pending = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "c1",
                    toolName = "tap",
                    input = "{}",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )
        val executed = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "c2",
                    toolName = "tap",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("done")),
                    approvalState = ToolApprovalState.Approved,
                ),
            ),
        )
        val approvedNotRun = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "c3",
                    toolName = "tap",
                    input = "{}",
                    approvalState = ToolApprovalState.Approved,
                ),
            ),
        )
        val plain = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))

        assertTrue(pending.hasPendingToolPart())
        assertFalse(executed.hasPendingToolPart())
        assertFalse("approved-but-not-run is not pending approval", approvedNotRun.hasPendingToolPart())
        assertFalse(plain.hasPendingToolPart())
    }

    // ---- 8.2 wiring ----

    @Test
    fun `queue requeue is wired into the send-job completion path`() {
        val queueSrc = repoFile("app/src/main/java/me/rerere/rikkahub/service/MessageQueue.kt").readText().replace("\r\n", "\n")
        assertTrue(queueSrc.contains("fun requeueFront(message: QueuedMessage)"))
        val svc = chatServiceSrc()
        assertTrue("cancelled dispatch must requeue the message", svc.contains("session.messageQueue.requeueFront(queued)"))
        assertTrue("requeue is gated on the never-persisted window", svc.contains("neverPersisted"))
    }

    // ---- 8.3 wiring ----

    @Test
    fun `boot repair sweep exists and is called from the app boot path`() {
        val svc = chatServiceSrc()
        assertTrue(svc.contains("suspend fun repairOrphanedPendingToolsOnBoot("))
        // S.1: the helper lives in ToolStateRepair.kt now.
        assertTrue(repoFile("app/src/main/java/me/rerere/rikkahub/service/ToolStateRepair.kt").readText().contains("hasPendingToolPart()"))
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("runChatPendingToolBootRepair"))
        assertTrue(app.contains("repairOrphanedPendingToolsOnBoot()"))
    }

    // ---- 8.4 wiring ----

    @Test
    fun `conversation move routes through the session-aware save`() {
        val svc = chatServiceSrc()
        assertTrue(svc.contains("suspend fun saveIfSessionTracked("))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("chatService.saveIfSessionTracked(conversation.id, updatedConversation)"))
    }

    // ---- 8.6 wiring: stamp before execute ----

    @Test
    fun `rerunTool stamps executionStartedAt before the tool runs`() {
        // I8.4 - the rerun body moved to ChatApprovalController.
        val svc = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText().replace("\r\n", "\n")
        val fnStart = svc.indexOf("suspend fun rerunToolInternal(")
        assertTrue("rerunToolInternal exists", fnStart >= 0)
        val preStamp = svc.indexOf("part.copy(executionStartedAt = startedAt)", fnStart)
        // The FIRST occurrence in rerunTool must precede its tool.execute call.
        val execute = svc.indexOf("tool.execute(toolPart.inputAsJson())", fnStart)
        assertTrue("pre-execute stamp present", preStamp in fnStart until execute)
    }
}
