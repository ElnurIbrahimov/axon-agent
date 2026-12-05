package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
 * R3.1: the chat screen changed one field (the chat's model, the room roster), then saved "the
 * live value" as a copy read before the save lock. A reply that ended while the save waited was
 * put back to its older text, in memory and on disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SaveLiveStateScenarioTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun `a save waiting for the lock never puts a finished reply back to older text`() {
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }

        // Something else is saving: the screen's save has to wait for the lock.
        val lock = rig.service.persistenceMutexFor(id)
        rig.drive { lock.lock() }
        val save = CoroutineScope(Dispatchers.Default).launch { rig.service.saveLiveState(id) }
        Thread.sleep(200)
        // The reply finishes while the save waits.
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello world" }
        rig.drive { lock.unlock() }
        rig.awaitState(id) { save.isCompleted }
        rig.awaitIdle(id)

        assertEquals("Hello world", rig.service.getConversationFlow(id).value.currentMessages.last().toText())
        assertEquals("Hello world", rig.persisted(id)!!.currentMessages.last().toText())
    }
}
