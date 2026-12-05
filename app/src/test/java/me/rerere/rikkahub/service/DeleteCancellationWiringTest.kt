package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 01-P1 wiring pins: conversation delete must tear the session down and mark the
 * id for the persistence guard, and every user-facing delete path must route through
 * ChatService.deleteConversation - the resurrection fix needs both halves, and the
 * service execute paths need a live service + Android runtime (same convention as
 * Phase8WiringTest).
 */
class DeleteCancellationWiringTest {

    @Test
    fun `history undo restore clears the ledger mark through the service`() {
        val svc = chatServiceSrc()
        assertTrue(svc.contains("suspend fun restoreConversation(conversation: Conversation)"))
        assertTrue(svc.contains("deletedConversations.clear(conversation.id)"))
        // The History page is gone (Phase H); the drawer's Recents undo is the restore path.
        val drawerVm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        assertTrue(drawerVm.contains("chatService.restoreConversation(conversation)"))
    }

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

    private fun mutationSrc(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatConversationMutationController.kt").readText().replace("\r\n", "\n")

    private fun chatServiceSrc(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")

    @Test
    fun `delete teardown marks the id before dropping the session`() {
        val svc = chatServiceSrc()
        // I8.2 - internal since ChatAuxJobController reads it (move-only split).
        assertTrue(svc.contains("internal val deletedConversations = DeletedConversationLedger()"))
        assertTrue(svc.contains("deletedConversations.mark(conversationId)"))
        assertTrue(svc.contains("fun markDeletedAndTearDown(conversationId: Uuid)"))
        assertTrue(svc.contains("dropSession(conversationId)"))
        assertTrue(svc.contains("auxJobs.cancelAll(conversationId)"))
        assertTrue(svc.contains("subAgentRegistry.cancelAllForParent(conversationId.toString())"))
    }

    @Test
    fun `a new turn stops only the helpers, never the last turn's memory work`() {
        // cancelAll here would cancel the previous turn's extraction after its guard marked it done.
        val begin = chatServiceSrc().substringAfter("internal fun beginMainGeneration(conversationId: Uuid) {").substringBefore("\n    }")
        assertTrue(begin, begin.contains("auxJobs.cancelForNewTurn(conversationId)"))
        assertFalse(begin, begin.contains("cancelAll"))
    }

    @Test
    fun `persistence refuses writes for deleted conversations`() {
        // I8.3 - persistConversationSnapshot moved to ChatConversationMutationController.
        val svc = mutationSrc()
        assertTrue(svc.contains("deletedConversations.isDeleted(conversationId)"))
        assertTrue(svc.contains("refusing write for deleted conversation"))
    }

    @Test
    fun `user-facing delete paths route through the cancel-aware service`() {
        // The drawer's delete and the chat's own Delete both go through ChatDrawerVM.deleteChat.
        val drawerVm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        assertTrue(drawerVm.contains("chatService.deleteConversation(conversation, ChatBinNote(ChatBinReason.DELETED, "))
        assertFalse(drawerVm.contains("conversationRepo.deleteConversation(conversation)"))
        val chatVm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertFalse(chatVm.contains("conversationRepo.deleteConversation(conversation)"))

        val routes = repoFile("app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(routes.contains("chatService.deleteConversation(conversation, "))
        assertFalse(routes.contains("conversationRepo.deleteConversation("))

        val assistantVm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/AssistantVM.kt").readText().replace("\r\n", "\n")
        assertTrue(assistantVm.contains("chatService.deleteConversationsOfAssistant(assistant.id, "))
        assertFalse(assistantVm.contains("conversationRepo.deleteConversationOfAssistant"))

        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("chatService.deleteConversation(conv)"))
    }

    @Test
    fun `conversation delete joins the fts crash guard`() {
        // Ten-lens 2026-10-11 F3 - the delete path must mark/clear like the save path, and
        // the boot heal must drop orphaned index rows when the conversation is gone.
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        val deleteBody = repo.substringAfter("suspend fun deleteConversation")
            .substringBefore("suspend fun searchMessages")
        assertTrue(deleteBody.contains("FtsSyncGuard.markPending"))
        assertTrue(deleteBody.contains("FtsSyncGuard.clearPending"))
        assertTrue(repo.contains("suspend fun dropOrphanedIndexRows(conversationId: Uuid)"))
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("repo.dropOrphanedIndexRows(uuid)"))
    }

    @Test
    fun `a chat screen releases only the session it holds`() {
        // A delete drops the session; a later one for the same id is someone else's, so the
        // deleted chat's screen leaving must not release it.
        val svc = chatServiceSrc()
        assertTrue(svc.contains("fun addConversationReference(conversationId: Uuid): ConversationSession"))
        assertTrue(svc.contains("if (sessions[session.id] === session) session.release()"))
        val chatVm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(chatVm.contains("chatService.releaseConversationReference(sessionRef)"))
        assertFalse(chatVm.contains("chatService.removeConversationReference(_conversationId)"))
        // The service's own launch helpers hold and let go of one session the same way.
        val launches = svc.substringAfter("private fun launchWithConversationReference(")
            .substringBefore("// ---- 对话状态访问 ----")
        assertFalse(launches.contains("removeConversationReference(conversationId)"))
        assertTrue(launches.split("releaseConversationReference(held)").size - 1 == 2)
    }

    // The conversation-delete purge is a behaviour test now: ConversationLinkPurgeTest.
}
