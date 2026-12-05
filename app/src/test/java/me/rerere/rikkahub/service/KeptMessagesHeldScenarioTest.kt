package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Messages kept from before Axon closed are held by their mark until he taps Resume: they never
 * run on their own. Whatever reads "he has a message waiting" must not count them, or the thing
 * that waits on them waits for ever (a long task, a room's standup, a team task, an approval).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeptMessagesHeldScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun text(s: String) = listOf<UIMessagePart>(UIMessagePart.Text(s))

    /** A message kept from before the app closed, held for his Resume. */
    private fun ChatEngineRig.keep(id: Uuid, s: String = "kept from before") =
        service.getOrCreateSession(id).messageQueue.enqueue(text(s), restored = true)

    @Test
    fun `a long task goes on to its next stretch while a kept message waits`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("All sorted."))
        val cut = UIMessage.assistant("Step one is done; next I check the logs.").copy(stopReason = "max_steps")
        val id = rig.newChat(listOf(UIMessage.user("sort the logs"), cut))
        rig.service.startLongTask(id, minutes = 30, capUsd = null)
        rig.drive { while (id !in rig.service.longTasks.value) delay(10) }
        rig.keep(id)

        rig.drive(timeoutMs = 10_000) { rig.service.continueLongTask(id) }

        assertEquals("the next stretch ran", 1, rig.provider.requests.size)
        assertTrue("the kept message still waits for Resume", rig.service.queueState(id)!!.messages.single().restored)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the standup sees a room with only kept messages as calm`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hi all"), UIMessage.assistant("hello")))
        rig.keep(id)

        assertTrue("a kept message never runs on its own", rig.service.roomIsCalm(id))
        rig.service.getOrCreateSession(id).messageQueue.enqueue(text("his new message"))
        assertFalse("his new message still makes the room busy", rig.service.roomIsCalm(id))
    }

    @Test
    fun `a team task is paused by his new message, not by a kept one`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("plan the trip"), UIMessage.assistant("on it")))
        rig.keep(id)

        // What the team task reads before each step (ChatRoomTeamTask.ownerWaiting).
        assertFalse(rig.service.roomHost.ownerMessageQueued(id))
        rig.service.getOrCreateSession(id).messageQueue.enqueue(text("wait, change the dates"))
        assertTrue(rig.service.roomHost.ownerMessageQueued(id))
    }

    @Test
    fun `a room member's approval survives the round end while a kept message waits`() {
        val rig = ChatEngineRig().also { rig = it }
        val asks = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(toolCallId = "c1", toolName = "shell", input = "{}", approvalState = ToolApprovalState.Pending),
            ),
        )
        val id = rig.newChat(listOf(UIMessage.user("clean the disk"), asks))
        rig.drive {
            rig.service.updateConversationState(id) { it.copy(roomMode = me.rerere.rikkahub.room.RoomMode.MENTION) }
        }
        rig.keep(id)

        // A round ends: the dispatcher looks for his message waiting behind the approval.
        rig.drive { rig.service.dispatchNextQueuedMessage(id) }
        rig.drive { delay(500) }

        val tool = rig.service.getConversationFlow(id).value.currentMessages.last().parts
            .filterIsInstance<UIMessagePart.Tool>().single()
        assertTrue("the approval still waits for his answer", tool.isPending)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `voice is not refused by a Stop pause that holds only kept messages`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("heard you"))
        val id = rig.newChat(listOf(UIMessage.user("hi"), UIMessage.assistant("hello")))
        val queue = rig.service.getOrCreateSession(id).messageQueue
        queue.pause()
        rig.keep(id)

        val answer = rig.drive(timeoutMs = 10_000) { rig.service.enqueueVoiceMessage(id, "what time is it").await() }

        assertEquals("heard you", answer)
        assertTrue("the kept message still waits for Resume", rig.service.queueState(id)!!.messages.single().restored)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a failed write neither sets the unreadable state aside nor says so`() {
        val key = androidx.datastore.preferences.core.stringPreferencesKey("queued_input_state_json")
        var prefs = androidx.datastore.preferences.core.preferencesOf(key to "{\"chats\":")
        var failWrites = true
        val store = QueuedInputStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
                override val data = kotlinx.coroutines.flow.flow { emit(prefs) }
                override suspend fun updateData(
                    transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
                ): androidx.datastore.preferences.core.Preferences {
                    val next = transform(prefs)
                    if (failWrites) throw java.io.IOException("disk full")
                    prefs = next
                    return next
                }
            },
        )
        val input = persistableInput(listOf(QueuedMessage(parts = text("new"))), emptyList(), 1L)

        val failed = kotlinx.coroutines.runBlocking { runCatching { store.put("c1", input) } }
        assertTrue(failed.isFailure)
        assertFalse("nothing was set aside, so he is not told", store.consumeMovedAside())
        assertEquals("{\"chats\":", prefs[key])

        failWrites = false
        kotlinx.coroutines.runBlocking { store.put("c1", input) }
        assertTrue("the write that lands sets it aside and tells him once", store.consumeMovedAside())
        assertFalse(store.consumeMovedAside())
    }
}
