package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R9.4, through the real engine: while a reply streams, and when it finishes, the earlier
 * messages of the chat keep their nodes, so the chat screen redraws only the reply being written.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamingNodeIdentityScenarioTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun `a streamed chunk leaves the earlier messages' nodes as they were`() {
        val u1 = UIMessage.user("first question")
        val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("first answer")))
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(u1, a1))
        val before = rig.service.getConversationFlow(id).value.messageNodes

        rig.send(id, "second question")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        val during = rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }.messageNodes

        assertSame(before[0], during[0])
        assertSame(before[1], during[1])
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id)
    }

    @Test
    fun `the reply finishing leaves the earlier messages' nodes as they were`() {
        // The finish used to copy every node: reasoning was "closed" on every message (a copy even
        // with none open), and the end-of-step image pass copies every message.
        val u1 = UIMessage.user("first question")
        val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("first answer")))
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(u1, a1))
        val before = rig.service.getConversationFlow(id).value.messageNodes

        rig.send(id, "second question")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }
        rig.provider.gate(MODEL_ID, 1).release()
        val after = rig.awaitIdle(id)

        assertEquals("Hello world", after.currentMessages.last().toText())
        assertSame(before[0], after.messageNodes[0])
        assertSame(before[1], after.messageNodes[1])
    }
}
