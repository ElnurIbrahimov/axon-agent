package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.AppOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Style mirroring learns how the owner writes from his own messages. A sub-agent's child chat
 * starts with the main agent's brief as its "user" message, and a scheduled job with its task:
 * those were recorded as his writing samples.
 */
class OwnerStyleSampleTest {

    private val chat = Uuid.random()
    private val attended: (Uuid) -> Boolean = { false }

    private fun assistantSays(text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    @Test
    fun `the owner's own last message is his sample`() {
        val messages = listOf(UIMessage.user("salam, necəsən?"), assistantSays("Yaxşıyam."), UIMessage.user("ok thx"))
        assertEquals("ok thx", ownerStyleSample(messages, chat, attended))
    }

    @Test
    fun `a sub-agent's brief is not the owner's writing`() {
        val brief = UIMessage.user("Research the three cheapest flights to Tbilisi and report back.")
            .copy(appOrigin = AppOrigin.SUB_AGENT)
        assertNull(ownerStyleSample(listOf(brief), chat, attended))
    }

    @Test
    fun `any message the app wrote is skipped, even in his own chat`() {
        listOf(AppOrigin.SCHEDULED_JOB, AppOrigin.AUTOMATION, AppOrigin.TERMUX, AppOrigin.SKILL_TEST).forEach { origin ->
            val messages = listOf(UIMessage.user("his words"), assistantSays("..."), UIMessage.user("job text").copy(appOrigin = origin))
            assertNull(origin, ownerStyleSample(messages, chat, attended))
        }
    }

    @Test
    fun `a run nobody is typing into records nothing`() {
        val messages = listOf(UIMessage.user("looks like a person, but the run is headless"))
        assertNull(ownerStyleSample(messages, chat, unattended = { it == chat }))
        assertNull("no conversation, no owner", ownerStyleSample(messages, null, attended))
    }

    @Test
    fun `a synthetic request and a blank message record nothing`() {
        assertNull(ownerStyleSample(listOf(UIMessage.user("carry on").copy(isSynthetic = true)), chat, attended))
        assertNull(ownerStyleSample(listOf(UIMessage.user("   ")), chat, attended))
        assertNull(ownerStyleSample(listOf(assistantSays("only the assistant spoke")), chat, attended))
    }

    @Test
    fun `text parts are joined, other parts ignored`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("see"),
                UIMessagePart.Image(url = "file:///photo.png"),
                UIMessagePart.Text("this"),
            ),
        )
        assertEquals("see this", ownerStyleSample(listOf(message), chat, attended))
    }
}
