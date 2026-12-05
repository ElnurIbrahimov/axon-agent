package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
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

/**
 * What he queued while a turn ran (follow-ups and steer notes) lived only in memory and died
 * with the process. It is now kept per chat and comes back when the chat screen opens it again:
 * paused, with a line saying Resume sends it. It never sends on its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QueuedInputRestoreScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun text(s: String) = listOf<UIMessagePart>(UIMessagePart.Text(s))

    private fun QueuedMessage.text() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    /** A chat whose previous process kept one queued message and one steer note. */
    private fun chatWithKeptInput(rig: ChatEngineRig) = rig.newChat(listOf(UIMessage.user("hi"), UIMessage.assistant("hello"))).also { id ->
        rig.drive {
            rig.queuedInput.put(
                id.toString(),
                persistableInput(listOf(QueuedMessage(parts = text("check the logs"))), listOf("use the new key"), 1L),
            )
        }
        // The process died: its in-memory session is gone.
        rig.service.dropSession(id)
    }

    private fun awaitKeptParts(rig: ChatEngineRig, count: Int) = rig.drive(timeoutMs = 5_000) {
        while (rig.queuedInput.allParts().size != count) delay(10)
    }

    @Test
    fun `the chat screen gets the kept queue back held, and only Resume sends it`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("on it"), reply("switched"))
        val id = chatWithKeptInput(rig)

        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }

        val queue = rig.service.getMessageQueueFlow(id).value
        assertFalse("the queue itself is not paused: the kept messages are held by their mark", queue.paused)
        assertTrue("they wait for Resume, and the panel shows it", queue.waitsForResume)
        assertTrue(queue.messages.all { it.restored })
        assertEquals(listOf("check the logs", "use the new key"), queue.messages.map { it.text() })
        val notice = rig.service.errors.value.single { it.conversationId == id }
        assertEquals(ChatErrorOrigin.WARNING, notice.origin)
        assertEquals("2 messages you queued before Axon closed are waiting — Resume sends them", notice.error.message)
        // The kept copy follows the queue again (take() removed it).
        awaitKeptParts(rig, 2)
        rig.drive { delay(500) }
        assertEquals("nothing sends on its own", 0, rig.provider.requests.size)

        rig.drive { rig.service.resumeMessageQueue(id) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.count { it.role == MessageRole.USER } == 3 }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(2, rig.provider.requests.size)
        assertTrue(rig.service.getMessageQueueFlow(id).value.messages.isEmpty())
        awaitKeptParts(rig, 0)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the chat screen closing right after the kept queue was taken still gets it back held`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = chatWithKeptInput(rig)
        var caller: kotlinx.coroutines.Job? = null
        // take() has committed (the kept copy is off disk) when the chat screen's scope is cancelled.
        rig.afterQueuedWrite = {
            rig.afterQueuedWrite = null
            caller?.cancel()
            kotlinx.coroutines.yield()
        }

        rig.drive {
            val open = launch { rig.service.initializeConversation(id, restoreQueuedInput = true) }
            caller = open
            open.join()
        }

        val queue = rig.service.getMessageQueueFlow(id).value
        assertEquals(
            "the kept messages are in the queue, held",
            listOf("check the logs", "use the new key"),
            queue.messages.map { it.text() },
        )
        assertTrue(queue.messages.all { it.restored })
        assertEquals(
            "2 messages you queued before Axon closed are waiting — Resume sends them",
            rig.service.errors.value.single { it.conversationId == id }.error.message,
        )
        // And they are on disk again for the next process.
        awaitKeptParts(rig, 2)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a fresh send while restored items wait is answered, and Resume then sends them in order`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("and that"), reply("on it"), reply("switched"))
        val id = chatWithKeptInput(rig)
        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }

        // He types something new before pressing Resume (the composer, a notification reply,
        // QuickAsk, the web page and a sub-agent's report all send the same way).
        rig.drive { rig.service.sendMessage(id, text("one more thing"), ownerTyped = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "and that" }
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.drive { delay(300) }

        assertEquals("only the new message went out", 1, rig.provider.requests.size)
        val queue = rig.service.getMessageQueueFlow(id).value
        assertEquals(listOf("check the logs", "use the new key"), queue.messages.map { it.text() })
        assertTrue("the kept messages still wait for Resume", queue.waitsForResume && queue.messages.all { it.restored })
        assertEquals(
            "the line saying Resume sends them stays",
            "2 messages you queued before Axon closed are waiting — Resume sends them",
            rig.service.errors.value.single { it.conversationId == id }.error.message,
        )

        rig.drive { rig.service.resumeMessageQueue(id) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.count { it.role == MessageRole.USER } == 4 }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals(
            listOf("hi", "one more thing", "check the logs", "use the new key"),
            rig.service.getConversationFlow(id).value.currentMessages.filter { it.role == MessageRole.USER }.map { it.toText() },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a Telegram message into a chat with kept messages starts its own turn`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("from the bot"))
        val id = chatWithKeptInput(rig)
        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }

        val ticket = rig.drive { rig.service.sendMessageForTurn(id, text("sent on Telegram"), ownerTyped = true) }
        rig.drive(timeoutMs = 8_000) { kotlinx.coroutines.withTimeout(5_000) { ticket.finished.await() } }

        assertTrue("its turn ran", ticket.userMessageId != null)
        assertEquals("from the bot", rig.service.getConversationFlow(id).value.currentMessages.last().toText())
        val queue = rig.service.getMessageQueueFlow(id).value
        assertEquals(listOf("check the logs", "use the new key"), queue.messages.map { it.text() })
        assertTrue(queue.messages.all { it.restored })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `deleting the chat while a save waits does not bring its queue back`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = chatWithKeptInput(rig) // write 1
        // Write 2 is the restore's take, write 3 the save right after it: held past the delete.
        rig.holdQueuedWrite = 3
        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }
        rig.drive(timeoutMs = 5_000) { while (rig.queuedWritesStarted.get() < 3) delay(10) }

        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value) }
        rig.drive { delay(500) }
        assertEquals(0, rig.drive { rig.queuedInput.allParts().size })

        rig.queuedWriteGate.complete(Unit)
        rig.drive(timeoutMs = 5_000) { while (rig.queuedWritesDone.get() < rig.queuedWritesStarted.get()) delay(10) }
        assertEquals("the late save does not restore a deleted chat's queue", 0, rig.drive { rig.queuedInput.allParts().size })
    }

    @Test
    fun `an unreadable kept state is set aside, saving goes on, and Clean still sees its files`() {
        val garbage = "{\"chats\":{\"c1\":{\"messages\":[{\"parts\":[\"{\\\"type\\\":\\\"image\\\"," +
            "\\\"url\\\":\\\"file:///data/user/0/app/files/upload/kept.png\\\"}\"]}]"
        var prefs = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.stringPreferencesKey("queued_input_state_json") to garbage,
        )
        val store = QueuedInputStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
                override val data = kotlinx.coroutines.flow.flow { emit(prefs) }
                override suspend fun updateData(
                    transform: suspend (t: androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
                ) = transform(prefs).also { prefs = it }
            },
        )
        fun key(name: String) = androidx.datastore.preferences.core.stringPreferencesKey(name)

        kotlinx.coroutines.runBlocking {
            store.put("c2", persistableInput(listOf(QueuedMessage(parts = text("new"))), emptyList(), 1L))
        }
        assertEquals("the unreadable text is moved aside, not lost", garbage, prefs[key("queued_input_state_unreadable")])
        assertTrue("he is told once", store.consumeMovedAside())
        assertFalse(store.consumeMovedAside())
        assertEquals(
            "saving goes on from a fresh state",
            listOf(text("new")),
            kotlinx.coroutines.runBlocking { store.take("c2") }!!.let { restoredInput(it).messages.map { m -> m.parts } },
        )

        val names = HashSet<String>()
        kotlinx.coroutines.runBlocking { store.allParts() }.forEach { me.rerere.rikkahub.data.repository.collectFileNames(it, names) }
        assertEquals("the uploads it names are still in use", setOf("kept.png"), names)
    }

    @Test
    fun `the chat says once that its kept queue could not be read`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hi"), UIMessage.assistant("hello")))
        rig.corruptQueuedInput("{\"chats\":")

        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }

        val notices = rig.service.errors.value.filter { it.conversationId == id }.map { it.error.message }
        assertEquals(listOf("The queue kept from before Axon closed could not be read back and was set aside"), notices)
        assertTrue(rig.service.getMessageQueueFlow(id).value.messages.isEmpty())
    }

    @Test
    fun `a kept message that no longer reads back is left out and he is told`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hi"), UIMessage.assistant("hello")))
        fun part(p: UIMessagePart) = me.rerere.rikkahub.utils.JsonInstant.encodeToString(UIMessagePart.serializer(), p)
        rig.drive {
            rig.queuedInput.put(
                id.toString(),
                PersistedChatInput(
                    messages = listOf(
                        PersistedQueuedMessage(parts = listOf(part(UIMessagePart.Text("see the photo")), "{\"type\":\"gone\"}")),
                        PersistedQueuedMessage(parts = listOf(part(UIMessagePart.Text("and this")))),
                    ),
                    savedAtMs = 1L,
                ),
            )
        }
        rig.service.dropSession(id)

        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }

        assertEquals(listOf("and this"), rig.service.getMessageQueueFlow(id).value.messages.map { it.text() })
        val notices = rig.service.errors.value.filter { it.conversationId == id }.map { it.error.message }
        assertTrue(notices.toString(), "1 message you queued before Axon closed could not be read back and was left out" in notices)
    }

    @Test
    fun `a headless open leaves the kept queue for the chat screen`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = chatWithKeptInput(rig)

        // A cron run or a Telegram message opens the chat: its own send must not wait behind a
        // paused queue, and it must not erase what he queued.
        rig.drive { rig.service.initializeConversation(id) }
        rig.drive { delay(500) }

        val queue = rig.service.getMessageQueueFlow(id).value
        assertFalse(queue.paused)
        assertTrue(queue.messages.isEmpty())
        assertEquals("the kept copy is untouched", 1, rig.drive { rig.queuedInput.allParts().size })
    }

    @Test
    fun `deleting the chat drops what it kept`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = chatWithKeptInput(rig)
        rig.drive { rig.service.initializeConversation(id, restoreQueuedInput = true) }
        awaitKeptParts(rig, 2)

        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value) }

        awaitKeptParts(rig, 0)
    }
}
