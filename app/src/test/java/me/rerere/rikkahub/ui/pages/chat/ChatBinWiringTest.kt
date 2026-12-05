package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Recently deleted" chats: the drawer row opens the sheet, the sheet restores and deletes for
 * good through the drawer's view model, and the locked-chats sheet offers only chats that are
 * still there (a binned locked chat was listed as an empty chat).
 */
class ChatBinWiringTest {

    private val drawer = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt")
    private val sheet = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatBinSheet.kt")
    private val drawerVm = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt")
    private val locked = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/LockedChats.kt")
    private val service = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt"))
    private val repo = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt"))

    @Test
    fun `the drawer shows the bin row and opens the sheet`() {
        assertTrue(SourcePin.contains(drawer, "ChatBinRow("))
        assertTrue(SourcePin.contains(drawer, "ChatBinSheet("))
        assertTrue(SourcePin.contains(sheet, "fun ChatBinRow("))
    }

    @Test
    fun `the sheet restores and deletes forever through the service`() {
        assertTrue(SourcePin.contains(drawerVm, "chatService.restoreFromBin("))
        assertTrue(SourcePin.contains(drawerVm, "chatService.deleteFromBinForever("))
        assertTrue("a restored chat takes the open chat's place", SourcePin.contains(sheet, "switchToChatPage(navController, "))
        assertTrue("Delete forever asks first", SourcePin.contains(sheet, "AppConfirmDialog("))
    }

    @Test
    fun `a binned locked chat is not offered as an empty chat`() {
        assertTrue(SourcePin.contains(locked, "filter { it in titles }"))
    }

    @Test
    fun `the locked chats count only counts chats that exist`() {
        val row = locked.substringAfter("internal fun LockedChatsRow(").substringBefore("internal fun LockedChatsSheet(")
        assertTrue("the row counts with the sheet's lookup", SourcePin.contains(row, "getTitlesByIds("))
        assertFalse("not every stored lock", SourcePin.contains(row, "locked.size)"))
    }

    @Test
    fun `a message-delete undo leaves the bin alone`() {
        // restoreConversation is shared by the chat-delete undo and the in-chat message-delete undo;
        // it never touches the bin.
        val undo = service.substringAfter("suspend fun restoreConversation(conversation: Conversation)")
            .substringBefore("suspend fun restoreFromBin(")
        assertFalse("the shared undo path must not touch the bin", undo.contains("forgetBinEntry("))
        // The drawer's chat-delete undo puts the bin's exact copy back (its restore empties the
        // entry); the snapshot is only for a chat that was never binned. Nothing forgets the entry
        // before that: forgetting it first threw the good copy away.
        val drawerUndo = drawerVm.substringAfter("suspend fun restoreConversation(conversation: Conversation)")
            .substringBefore("fun saveScrollPosition(")
        val fromBin = drawerUndo.indexOf("chatService.restoreFromBin(conversation.id)?.let { return it }")
        val snapshot = drawerUndo.indexOf("chatService.restoreConversation(conversation)")
        assertTrue("the bin first, the snapshot only without an entry: $fromBin $snapshot", fromBin in 0 until snapshot)
        assertFalse("the undo never forgets the entry itself", drawerUndo.contains("forgetBinEntry("))
    }

    @Test
    fun `the bin copy is kept in the delete's own transaction before the row goes`() {
        val delete = repo.substringAfter("suspend fun deleteConversation(").substringBefore("suspend fun searchMessages")
        val tx = delete.indexOf("database.withTransaction {")
        val keep = delete.indexOf("chatBin.keep(")
        val rowDelete = delete.indexOf("conversationDAO.delete(")
        // The first statement after the transaction block.
        val after = delete.indexOf("messageFtsManager.deleteConversation(")
        assertTrue("transaction, then keep, then the row delete, all before the index cleanup: $tx $keep $rowDelete $after",
            tx in 0 until keep && keep < rowDelete && rowDelete < after)
    }

    @Test
    fun `restore drops a ghost session outside the lock and never a live twin's`() {
        val restore = service.substringAfter("suspend fun restoreFromBin(conversationId: Uuid)")
            .substringBefore("suspend fun deleteFromBinForever(")
        val drop = restore.indexOf("dropSession(conversationId)")
        val lock = restore.indexOf("persistenceMutexFor(conversationId).withLock")
        assertTrue("dropped before the lock it would remove: $drop $lock", drop in 0 until lock)
        assertTrue(SourcePin.contains(restore, "if (!conversationRepo.existsConversationById(conversationId)) dropSession(conversationId)"))
    }

    @Test
    fun `a deleted or binned chat's background research stops before the row goes`() {
        // A deleted chat's deep run kept spending for up to 30 minutes, and its paused run's
        // resume put the deleted row back.
        val one = service.substringAfter("suspend fun deleteConversation(conversation: Conversation, bin: ChatBinNote? = null)")
            .substringBefore("private fun endTermuxSessionsOf(")
        val stop = one.indexOf("stopResearchOf(listOf(conversation.id))")
        val delete = one.indexOf("conversationRepo.deleteConversation(conversation, bin)")
        assertTrue("the runs stop before the repo delete: $stop $delete", stop in 0 until delete)
        val all = service.substringAfter("suspend fun deleteConversationsOfAssistant(assistantId: Uuid, bin: ChatBinNote? = null)")
            .substringBefore("private suspend fun keepLockOnMovedEntries(")
        val stopAll = all.indexOf("stopResearchOf(conversations.map { it.id })")
        val deleteAll = all.indexOf("conversationRepo.deleteConversationOfAssistant(assistantId, bin)")
        assertTrue("the assistant's chats' runs stop first: $stopAll $deleteAll", stopAll in 0 until deleteAll)
        // The same release a history delete makes, minus the row (the repo purge drops it): the work,
        // the notes, the checkpoint and the paused notification all go.
        val helper = service.substringAfter("private suspend fun stopResearchOf(").substringBefore("\n    }\n")
        assertTrue(SourcePin.contains(helper, "ResearchWork.release(context, researchCheckpoints, run.id)"))
        val worker = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ResearchWorker.kt"))
        val release = worker.substringAfter("suspend fun release(").substringBefore("\n    }\n")
        for (step in listOf(
            "cancel(context, runUid)",
            "ResearchNotes.clear(context, runUid)",
            "checkpoints?.clear(runUid)",
            "context.cancelNotification(notificationId(runUid))",
        )) {
            assertTrue(step, SourcePin.contains(release, step))
        }
        val historyDelete = worker.substringAfter("suspend fun delete(").substringBefore("\n    }\n")
        assertTrue("the history delete releases the same way", SourcePin.contains(historyDelete, "release(context, checkpoints, runUid)"))
    }

    @Test
    fun `an untitled chat has the drawer's name in both delete dialogs and in Recently deleted`() {
        // The drawer said "New message", the bin "New chat", and the drawer's dialog Delete "".
        val untitled = "title.ifBlank { stringResource(R.string.chat_page_new_message) }"
        val list = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ConversationList.kt")
        assertTrue("the drawer row", SourcePin.contains(list, "conversation.title.ifBlank { stringResource(id = R.string.chat_page_new_message) }"))
        val drawerDialog = drawer.substringAfter("pendingDeleteConversation?.let { conv ->").substringBefore("folderToDelete?.let")
        assertTrue("the drawer's delete dialog", SourcePin.contains(drawerDialog, "conv.$untitled"))
        val page = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        val pageDialog = page.substringAfter("onDismiss = { confirmDeleteChat = false },").substringBefore("if (roomSheetVisible)")
        assertTrue("the chat's own delete dialog", SourcePin.contains(pageDialog, "conversation.$untitled"))
        assertTrue("Recently deleted", SourcePin.contains(sheet, "val untitled = stringResource(R.string.chat_page_new_message)"))
        for ((where, code) in listOf("drawer dialog" to drawerDialog, "chat dialog" to pageDialog, "bin" to sheet)) {
            assertFalse("$where never says New chat", SourcePin.contains(code, "R.string.chat_page_new_chat"))
        }
        // T7: the chat's own top bar and its options sheet name it as the drawer does too.
        assertTrue("the chat's top bar", SourcePin.contains(page, "title = conversation.$untitled"))
        val options = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatOptionsSheet.kt")
        assertTrue("the options sheet", SourcePin.contains(options, "text = conversation.$untitled"))
        assertFalse("the chat page never says New chat", SourcePin.contains(page, "R.string.chat_page_new_chat"))
        assertFalse("the options sheet never says New chat", SourcePin.contains(options, "R.string.chat_page_new_chat"))
    }

    @Test
    fun `the backup browser names the nameless built-in assistant as the app does, not by its id`() {
        // T7: "Pick chats from a backup" showed the default assistant's id.
        val page = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/browser/BackupBrowserPage.kt")
        assertTrue(SourcePin.contains(page, "RoomText.memberName(assistant.name, stringResource(R.string.assistant_page_default_assistant))"))
        assertFalse(SourcePin.contains(page, "assistant.name.ifBlank { assistant.id }"))
    }
}
