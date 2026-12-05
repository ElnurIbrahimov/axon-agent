package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R3.1: room work that changes one field saves with persistLiveState, which writes the live state
 * to the database without swapping a snapshot back in (a whole-snapshot save put a streaming
 * member's older text back). The race itself needs two writers at once; this pins what the
 * helper does with one: the change and the partial reply reach the row, and the live state
 * keeps streaming on top of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatPersistLiveStateTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun `a field change saved mid-stream reaches the row and the stream carries on`() {
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }

        rig.service.updateConversationState(id) { it.copy(title = "Planning") }
        rig.drive { rig.service.persistLiveState(id) }

        val saved = rig.persisted(id)!!
        assertEquals("Planning", saved.title)
        assertEquals("Hello", saved.currentMessages.last().toText())

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id)
        val done = rig.persisted(id)!!
        assertEquals("Planning", done.title)
        assertEquals("Hello world", done.currentMessages.last().toText())
    }
}
