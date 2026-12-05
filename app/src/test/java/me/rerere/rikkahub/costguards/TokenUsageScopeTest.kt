package me.rerere.rikkahub.costguards

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * check_token_usage read whichever conversation id it was given, and with none it read the app's
 * most recent chat: one assistant could read the size of another assistant's chats, including an
 * incognito one. It now reads the caller's own chat by default, and another chat only when it
 * belongs to the caller's assistant and is not incognito.
 */
class TokenUsageScopeTest {

    private val mine = Uuid.random()
    private val other = Uuid.random()
    private val callerChat = Uuid.random()
    private val caller = ToolInvocationContext(callerAssistantId = mine.toString(), callerConversationId = callerChat.toString())

    private fun chat(assistant: Uuid, incognito: Boolean = false, id: Uuid = Uuid.random()) =
        Conversation.ofId(id, assistantId = assistant).copy(isEphemeral = incognito)

    @Test
    fun `with no id the caller's own chat is read`() {
        assertEquals(callerChat, tokenUsageConversationId(requested = null, caller = caller))
        assertNull("a caller without a chat must name one", tokenUsageConversationId(null, ToolInvocationContext(callerAssistantId = mine.toString())))
    }

    @Test
    fun `another assistant's chat or an incognito chat is refused`() {
        assertNull(tokenUsageRefusal(chat(mine), caller))
        assertEquals("not_your_conversation", tokenUsageRefusal(chat(other), caller))
        assertEquals("incognito_conversation", tokenUsageRefusal(chat(mine, incognito = true), caller))
        assertNull("the caller's own incognito chat is fine", tokenUsageRefusal(chat(mine, incognito = true, id = callerChat), caller))
    }
}
