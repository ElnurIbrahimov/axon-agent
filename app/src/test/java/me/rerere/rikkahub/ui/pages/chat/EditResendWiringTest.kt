package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D1-P1-2 - "edit and resend" used to edit only: `editMessage` adds a sibling
 * variant and saves, but nothing generated a reply for the edited text, so the old answer
 * stayed downstream. Both entry points (composer + REST edit route) must regenerate from
 * the variant the edit selected.
 *
 * Source pin: the behaviour needs a live ChatService to assert end-to-end; this pins the
 * wiring so a refactor cannot silently drop the regenerate half again.
 */
class EditResendWiringTest {

    private val chatVm = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt")
    private val routes =
        SourcePin.text("app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt")

    @Test
    fun `composer edit regenerates from the edited variant`() {
        assertTrue(
            "ChatVM.handleMessageEdit must locate the edited variant",
            SourcePin.contains(chatVm, "getMessageNodeByMessageId(messageId)"),
        )
        assertTrue(
            "ChatVM.handleMessageEdit must regenerate after editing",
            SourcePin.contains(chatVm, "chatService.regenerateAtMessage(_conversationId, edited)"),
        )
    }

    @Test
    fun `rest edit route regenerates from the edited variant`() {
        assertTrue(
            "the edit route must regenerate the reply after the edit",
            SourcePin.contains(
                routes,
                "?.let { chatService.regenerateAtMessage(uuid, it) }",
            ),
        )
    }
}
