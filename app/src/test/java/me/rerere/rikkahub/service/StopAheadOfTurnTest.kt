package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B9b fix round 2 (N5): a Telegram /stop handled while the message sent after it already runs (a
 * backlog) left everything running and said "Nothing to stop". It stops what runs ahead of that
 * message now (a generation the message waits behind), and the message still gets its answer; once
 * the message has started, nothing of it stops.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StopAheadOfTurnTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `what runs ahead of the later message stops, and the later message still runs`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Earlier answer.", pauseAfterChunk = 1), reply("Later answer."))
        val id = rig.newChat()
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("earlier"))) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        // The later message waits behind it.
        val later = rig.drive { rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("later")), ownerTyped = true) }

        val stopped = rig.drive(timeoutMs = 30_000) { rig.service.stopGeneration(id, aheadOf = later) }

        assertTrue("the generation ahead of it stopped", stopped)
        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        assertTrue(rig.provider.stopped.toString(), "$MODEL_ID#1" in rig.provider.stopped)
        rig.provider.gate(MODEL_ID, 1).release()
    }

    @Test
    fun `once the later message has started, the stop leaves it alone`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Later answer.", pauseAfterChunk = 1))
        val id = rig.newChat()
        val later = rig.drive { rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("later")), ownerTyped = true) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)

        val stopped = rig.drive(timeoutMs = 30_000) { rig.service.stopGeneration(id, aheadOf = later) }
        rig.provider.gate(MODEL_ID, 1).release()

        assertFalse("its own generation is not stopped", stopped)
        rig.awaitState(id, timeoutMs = 30_000) { c -> c.currentMessages.any { it.toText() == "Later answer." } }
        assertFalse(rig.service.getOrCreateSession(id).messageQueue.state.value.paused)
    }
}
