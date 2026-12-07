package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M24a - micro-batch wiring pins (copy tick, rename, delete undo, draft hint). */
class DeleteUndoWiringTest {

    @Test
    fun `delete goes through the vm and undo restores the snapshot`() {
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("vm.deleteMessage(it)"))
        assertTrue(page.contains("DeleteUndoBar("))
        assertTrue(page.contains("vm.undoDelete()"))
        assertFalse(page.contains("pendingDeleteMessage"))
        val vm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun undoDelete()"))
        assertTrue(vm.contains("chatService.restoreConversation(undo.snapshot)"))
        assertTrue(vm.contains("DELETE_UNDO_WINDOW_MS"))
        assertTrue(vm.contains("_draftRestored.value = true"))
        val service = java.io.File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun restoreConversation(conversation: Conversation)"))
    }

    @Test
    fun `deleting a chat leaves no ghost behind Back and its undo lives in the drawer view model`() {
        // The undo used to be a remember inside the deleted chat's own drawer, gone with its entry.
        val drawer = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt").readText().replace("\r\n", "\n")
        assertFalse(drawer.contains("undoDeletedConversation"))
        assertTrue(drawer.contains("drawerVm.undoDeleted.collectAsStateWithLifecycle()"))
        assertTrue(drawer.contains("drawerVm.undoDelete"))
        assertTrue(drawer.contains("drawerVm.deleteChat(conv)"))
        assertTrue(drawer.contains("navController.dropDeletedChat(conv.id.toString(), Screen.Chat(Uuid.random().toString()))"))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("drawerVm.deleteChat(conversation)"))
        assertTrue(page.contains("navController.dropDeletedChat(conversation.id.toString(), me.rerere.rikkahub.Screen.Chat(Uuid.random().toString()))"))
        val drawerVm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        // The chat-delete undo goes through the drawer's restore, which puts the bin's copy back.
        val undo = drawerVm.substringAfter("fun undoDelete(").substringBefore("\n    }\n")
        assertTrue(undo.contains("onRestored(restoreConversation(snapshot))"))
        assertTrue(
            "cleared after 7 s only while it is still the same delete",
            drawerVm.contains("if (_undoDeleted.value === snapshot) _undoDeleted.value = null"),
        )
    }

    @Test
    fun `the open chat picked again closes the drawer and a deleted chat's undo shows on the page`() {
        val drawer = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt").readText().replace("\r\n", "\n")
        // switchChat leaves the stack alone for the open chat; the drawer closed only because a new page came up.
        assertTrue(drawer.contains("if (id == currentId) onCloseDrawer() else switchToChatPage(navController, id)"))
        assertTrue(drawer.contains("onClick = { pickChat(it.id) }"))
        assertTrue(drawer.contains("onOpen = { pickChat(it.id) }"))
        assertTrue("the locked chats pick the same way", drawer.contains("LockedChatsSheet(onDismiss = { showLockedChats = false }, onPick = pickChat)"))
        assertTrue("a failed delete says so", drawer.contains("} else toaster.show(deleteFailed, type = ToastType.Error)"))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        // Deleting the open chat brings up a new page with the drawer closed: the Undo shows there,
        // and not twice while the drawer (which has its own) is open.
        assertTrue(page.contains("val undoDeletedChat by drawerVm.undoDeleted.collectAsStateWithLifecycle()"))
        assertTrue(page.contains("undoDeletedChat?.takeIf { !bigScreen && !drawerState.isOpen }"))
        assertTrue("a failed delete says so", page.contains("} else toaster.show(deleteFailed, type = ToastType.Error)"))
        val drawerVm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        val restore = drawerVm.substringAfter("fun restoreFromBin(").substringBefore("fun deleteForever(")
        assertTrue("a bin restore ends that chat's Undo", restore.contains("_undoDeleted.value = undoAfterBinRestore(_undoDeleted.value, id)"))
    }

    @Test
    fun `both copy sites confirm visibly`() {
        val actions = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageActions.kt").readText().replace("\r\n", "\n")
        assertTrue(actions.contains("copied = true"))
        assertTrue(actions.contains("R.string.copied"))
        val code = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/richtext/HighlightCodeBlock.kt").readText().replace("\r\n", "\n")
        assertTrue(code.contains("R.string.copied"))
    }

    @Test
    fun `older messages keep actions on demand`() {
        // improve-10 M30
        val message = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt").readText().replace("\r\n", "\n")
        assertTrue(message.contains("actionRowVisible("))
        assertTrue(message.contains("branchesExist"))
        assertTrue(message.contains("visible = showActions,"))
    }

    @Test
    fun `send morph animates and haptics speak a vocabulary`() {
        // improve-10 M29
        val input = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt").readText().replace("\r\n", "\n")
        assertTrue(input.contains("AnimatedContent("))
        assertTrue(input.contains("sendStopIcon"))
        val list = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt").readText().replace("\r\n", "\n")
        assertTrue(list.contains(".animateItem("))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("deleteHaptic.performHapticFeedback(HapticFeedbackType.LongPress)"))
        assertTrue(page.contains("finishHaptic.performHapticFeedback(HapticFeedbackType.SegmentTick)"))
    }

    @Test
    fun `large-screen cap and permanent drawer frame are wired`() {
        // improve-10 M28 - one outer width policy shared with the composer.
        val list = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt").readText().replace("\r\n", "\n")
        assertTrue(list.contains("chatColumnWidth()"))
        val layout = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatLayout.kt").readText().replace("\r\n", "\n")
        assertTrue(layout.contains("widthIn(max = ChatColumnMaxWidth)"))
        val drawer = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt").readText().replace("\r\n", "\n")
        assertTrue(drawer.contains("permanent: Boolean = false"))
        assertTrue(drawer.contains("drawerFrame"))
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("permanent = true"))
    }

    @Test
    fun `drawer search and relative time are wired`() {
        // improve-10 M27
        val vm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun setSearchQuery(query: String)"))
        assertTrue(vm.contains("searchConversationsOfAssistantPaging(assistantId, query, messageHits)"))
        val repo = java.io.File("src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.replace("\r\n", "\n").contains("fun searchConversationsOfAssistantPaging(\n        assistantId: Uuid,\n        titleKeyword: String,"))
        val row = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ConversationList.kt").readText().replace("\r\n", "\n")
        assertTrue(row.contains("relativeUpdatedLabel(conversation.updateAt)"))
    }

    @Test
    fun `jump-to-bottom pill and larger jumper targets`() {
        // improve-10 M26
        val list = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt").readText().replace("\r\n", "\n")
        assertTrue(list.contains("showJumpDown"))
        assertTrue(list.contains("newSince"))
        assertTrue(list.contains("Modifier.size(44.dp)"))
        assertTrue(list.contains("\"+\$count\""))
    }

    @Test
    fun `streaming presentation hides the loader and paces the reply`() {
        // improve-10 M25
        val list = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt").readText().replace("\r\n", "\n")
        assertTrue(list.contains("if (loading && !lastStreamsText)"))
        val message = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt").readText().replace("\r\n", "\n")
        assertTrue(message.contains("rememberPacedText("))
        assertTrue(message.contains("LocalStreamTail provides"))
    }

    @Test
    fun `persisted reminder dismissal is wired`() {
        // U3 - a block's card / code choice is its own now (ArtifactBlockCardTest); the old sticky
        // setting is gone (saved settings still load: unknown keys are ignored).
        val prefs = java.io.File("src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertFalse(prefs.contains("keepCodePreview"))
        assertTrue(prefs.contains("val dismissedAt: Long = 0L"))
        val card = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/ui/BackupReminderCard.kt").readText().replace("\r\n", "\n")
        assertTrue(card.contains("recentlyDismissed"))
        val drawer = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt").readText().replace("\r\n", "\n")
        assertTrue(drawer.contains("dismissedAt = System.currentTimeMillis()"))
    }

    @Test
    fun `renaming an empty chat is allowed`() {
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertFalse(page.contains("chat_page_edit_title_warning"))
        assertTrue(page.contains("drawerVm.requestRenameConversation(conversation)"))
    }

    @Test
    fun `a 1-1 chat skips the room, read-aloud and export work on every streamed tick`() {
        // Each walked the whole chat per tick (keying on messageNodes compares every node), in
        // every chat, rooms or not, read-aloud on or off, export sheet open or not.
        val pin = me.rerere.rikkahub.testsupport.SourcePin
        // The room's page state lives in its own file; the chat page builds it once per pass.
        val roomState = pin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/room/RoomChatState.kt")
        assertTrue(pin.contains(roomState, "val asideLineIds = if (conversation.roomMode.isRoom) {"))
        assertTrue(pin.contains(roomState, "val roomSpeakers = if (conversation.roomMode.isRoom) {"))
        val tts = pin.stripComments(pin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/TTSAutoPlay.kt"))
        val body = tts.substringAfter("fun TTSAutoPlay(vm: ChatVM, setting: Settings, conversation: Conversation) {").trimStart()
        assertTrue(body.take(120), body.startsWith("if (!setting.displaySetting.autoPlayTTSAfterGeneration) return"))
        val list = pin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt")
        assertTrue(pin.contains(list, "selectedMessages = if (showExportSheet) {"))
    }

    @Test
    fun `the composer's send, steer and long-send stay the same while a reply streams`() {
        // They captured the conversation, so every streamed tick made new lambdas and redrew the
        // composer (and its text field) while he typed a follow-up.
        val pin = me.rerere.rikkahub.testsupport.SourcePin
        val page = pin.stripComments(pin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt"))
        assertTrue(pin.contains(page, "val latestConversation by rememberUpdatedState(conversation)"))
        val sends = page.substringAfter("onSendClick = {").substringBefore("onUpdateChatModel = { model -> vm.setChatModel(model) },")
        assertTrue(sends, sends.contains("onSteerClick = {") && sends.contains("onLongSendClick = {"))
        assertTrue(sends, sends.contains("latestConversation."))
        assertFalse(sends, sends.replace("latestConversation.", "").contains("conversation."))
        assertTrue(pin.contains(page, "val openRoomSheet = remember(vm) { vm::openRoomSheet }"))
        assertTrue(pin.contains(page, "onOpenModels = if (conversation.roomMode.isRoom) openRoomSheet else null,"))
    }
}
