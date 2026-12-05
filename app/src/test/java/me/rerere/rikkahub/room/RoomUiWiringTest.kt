package me.rerere.rikkahub.room

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/rooms P4 - the UI wiring pins.
 *
 * Each assertion guards a seam that is invisible from behaviour tests but silently breaks the
 * feature when it regresses: the avatar of a peer, the pass chip, the `@` palette, and the way
 * into the room sheet. Same repo-scan style the other UI contracts in this repo use, because the
 * fakes in `:app` cannot render Compose.
 */
class RoomUiWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun text(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `the message list resolves the speaker, not the conversation`() {
        val list = text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt")
        assertTrue(
            "a turn must resolve its assistant from message.speakerId",
            list.contains("assistantById[message.speakerId ?: conversation.assistantId]"),
        )
        assertTrue(
            "ChatMessage must receive the per-message assistant",
            list.contains("assistant = assistantFor(node.currentMessage)"),
        )
    }

    @Test
    fun `a room marker renders as a chip and nothing else`() {
        val message = text("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt")
        // audit/2026-10-29 3.6 - both marker kinds (passed, failed) take this branch: neither has
        // content, and a failure must not fall through to the bubble machinery and render empty.
        val marker = message.indexOf("if (RoomPass.isDropped(message))")
        assertTrue("the marker branch must exist", marker > 0)
        val branch = message.substring(marker, message.indexOf("return", marker) + 6)
        assertTrue("the branch renders the chip", branch.contains("RoomPassChip("))
        assertTrue(
            "and distinguishes a failure from a pass",
            branch.contains("failed = RoomPass.isFailure(message)"),
        )
        assertTrue(
            "and returns before the bubble/action machinery",
            branch.contains("return"),
        )
    }

    @Test
    fun `the composer offers members only inside a room`() {
        val page = text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue(
            "the room palette is gated on the room mode",
            page.contains("if (conversation.roomMode.isRoom && roomMembers.isNotEmpty())"),
        )
        assertTrue(
            "and is built from the roster",
            page.contains("RoomMentionCompletionProvider("),
        )
    }

    @Test
    fun `the room strip is a top bar element and the sheet has one owner`() {
        val page = text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue("the strip renders for rooms only", page.contains("if (conversation.roomMode.isRoom)"))
        assertTrue("the strip opens the sheet", page.contains("onClick = { vm.openRoomSheet() }"))
        assertTrue(
            "the sheet is rendered from the VM's flag, once",
            page.contains("if (roomSheetVisible)") && page.contains("RoomSettingsSheet("),
        )
        // A 1:1 chat becomes a room from its options sheet (tap the title); that the Room row
        // reaches the callback is ChatOptionsContentTest's behaviour test.
        assertTrue(
            "a 1:1 chat can become a room from the chat options",
            page.contains("onOpenRoom = { vm.openRoomSheet() }"),
        )
    }

    @Test
    fun `room edits mutate the live session and write through`() {
        val vm = text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt")
        // The live session first: it is what the transcript renders from, and the only writer
        // that works before the chat has a row (saveConversation early-returns for an unsaved
        // conversation, which is how "add member" looked broken on device).
        assertTrue(
            "a room edit must mutate the live session",
            vm.contains("chatService.updateConversationState(_conversationId) { current ->"),
        )
        assertTrue(
            "and write through so a saved chat keeps the roster",
            vm.contains("chatService.saveLiveState(_conversationId)"),
        )
        assertTrue("members are capped", vm.contains("RoomScheduler.MAX_MEMBERS"))
        assertTrue("and a room cannot shrink below two", vm.contains("RoomScheduler.MIN_MEMBERS"))
    }

    @Test
    fun `the room view is applied to the wire copy, never to the persisted list`() {
        val service = text("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt")
        // audit/2026-10-29 2.4 - the pre-fix wiring projected here, and the same list was then
        // written back through the positional updateCurrentMessages. Pinned as an absence.
        assertFalse(
            "ChatService must not pre-project the list it also persists",
            service.contains("val projectedMessages"),
        )
        assertTrue(
            "the room view travels as a specification",
            service.contains("me.rerere.rikkahub.room.buildRoomPromptContext("),
        )
        assertTrue(
            "generateText receives the stored history",
            service.contains("messages = messagesForGeneration"),
        )
        val loop = text("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(
            "the wire build applies the projection",
            loop.contains("room?.projection"),
        )
    }

    @Test
    fun `the round routes mentions over the names the room shows`() {
        // T7: a nameless member is "Default assistant" in the To-line; the round must match
        // "@Default assistant" on that same name (RoomIdentityTest drives RoomText.memberNames).
        val round = text("app/src/main/java/me/rerere/rikkahub/service/chat/ChatRoomRoundController.kt")
        assertTrue(
            "both round entry points",
            Regex("""RoomText\.memberNames\(settings\.assistants, defaultMemberName\)""").findAll(round).count() == 2,
        )
        assertFalse(round.contains("settings.assistants.associate { it.id to it.name }"))
    }

    @Test
    fun `the default member name is read each round, not once`() {
        // Fix round 1, m8: a language change made a lazily cached name stale.
        val round = text("app/src/main/java/me/rerere/rikkahub/service/chat/ChatRoomRoundController.kt")
        assertFalse(round.contains("defaultMemberName: String by lazy"))
        assertTrue(round.contains("RoomText.useDefaultMemberName("))
    }
}
