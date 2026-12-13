package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.usage.HelperCost
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the engine keeps per chat goes when the chat's session or turn does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SessionLeftoversScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a deleted chat's stopped turn is let go once it has ended`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))

        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value) }

        // Kept for an Undo only while the stopped turn still runs; a delete never undone held it for good.
        rig.awaitValue(timeoutMs = 5_000, what = { "still held: ${rig.service.stoppedTurns.keys}" }) {
            true.takeIf { !rig.service.stoppedTurns.containsKey(id) }
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room's presence goes with its session unless a screen still watches it`() {
        val rig = ChatEngineRig().also { rig = it }
        val unwatched = rig.newChat()
        rig.service.roomPresenceFlow(unwatched)
        assertTrue(rig.service.rooms.roomPresences.containsKey(unwatched))
        rig.service.dropSession(unwatched)
        assertFalse("kept for every room ever opened", rig.service.rooms.roomPresences.containsKey(unwatched))

        val watched = rig.newChat()
        val screen = rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { rig.service.roomPresenceFlow(watched).collect { } }
        try {
            rig.service.dropSession(watched)
            assertTrue("a screen still reads it", rig.service.rooms.roomPresences.containsKey(watched))
        } finally {
            screen.cancel()
        }
    }

    @Test
    fun `a room's helper spend lets go of its own session only`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = me.rerere.rikkahub.room.RoomMode.OPEN_FLOOR, roomHostId = c.assistantId)
            }
            rig.service.persistLiveState(id)
        }
        // A helper call's cost lands while the room is idle: it is saved a moment later.
        rig.service.rooms.addHelperSpend(id, HelperCost(usd = 0.01, tokens = 100))
        // Meanwhile the chat's session is dropped (a delete, /new) and the chat screen opens a new one.
        rig.service.dropSession(id)
        val screen = rig.service.addConversationReference(id)

        val until = System.nanoTime() + 3_000_000_000L
        rig.awaitValue(timeoutMs = 6_000) { true.takeIf { System.nanoTime() > until } }

        assertSame(screen, rig.service.sessions[id])
        assertTrue("the screen's hold on its session stands", screen.isInUse)
        rig.service.releaseConversationReference(screen)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
