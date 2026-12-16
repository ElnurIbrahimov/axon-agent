package me.rerere.rikkahub.service

import android.app.Application
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B9 (E3): the approval controller through the real engine. The Always grant is written off the
 * main thread (it held the store's lock on Main), and four read-the-source pins on
 * ChatApprovalController are behaviour here: the screen-read grant (ScreenPackageGrantTest), a failed
 * resume ending the long task (ToolApprovalAllowListTest), the boot sweep (ChatDurabilityTest) and
 * the re-run's started mark (Phase8WiringTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalSeamScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** The tool_approval store in memory; notes whether each write ran on the main thread. */
    private class RecordingStore : DataStore<Preferences> {
        val writesOnMain = CopyOnWriteArrayList<Boolean>()
        private val held = AtomicReference(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = flow { emit(held.get()) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writesOnMain += Looper.myLooper() == Looper.getMainLooper()
            return lock.withLock { transform(held.get()).also { held.set(it) } }
        }
    }

    private val store = RecordingStore()

    private fun asking(name: String) = Tool(
        name = name,
        description = "test tool",
        needsApproval = { true },
        execute = { listOf(UIMessagePart.Text("done: $name")) },
    )

    /** A rig whose approval store is [store] (set before the engine is first built). */
    private fun rigWith(vararg tools: Tool): ChatEngineRig {
        val rig = ChatEngineRig(tools.toList()).also { rig = it }
        rig.koin.loadModules(listOf(module { single { ToolApprovalPreferences(rig.app, store) } }), allowOverride = true)
        return rig
    }

    private val prefs: ToolApprovalPreferences get() = rig!!.koin.get()

    private fun ChatEngineRig.awaitPending(id: Uuid) = awaitState(id) { c ->
        c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
    }

    /** The grant is written off the turn (NonCancellable); poll until [landed] holds. */
    private fun ChatEngineRig.awaitStore(landed: suspend () -> Boolean): Boolean {
        repeat(50) {
            if (drive { landed() }) return true
            drive { kotlinx.coroutines.delay(50) }
        }
        return drive { landed() }
    }

    @Test
    fun `an Always grant is written off the main thread`() {
        val rig = rigWith(asking("send_note"))
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("sent"))
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitPending(id)
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true, scope = ChatService.ApprovalScope.Always) }
        rig.awaitIdle(id)
        assertTrue("the grant is kept", rig.awaitStore { "send_note" in prefs.current() })
        assertTrue(store.writesOnMain.isNotEmpty())
        assertFalse("no grant write ran on the main thread: ${store.writesOnMain}", true in store.writesOnMain)
    }

    @Test
    fun `a screen read's Always grants the app it was about, not the tool everywhere`() {
        val rig = rigWith(asking("read_window_tree"))
        rig.provider.script(MODEL_ID, reply("it is a chat"))
        // The call asked about a control in another app: the card's point names that app.
        val point = ApprovalPoint(label = "Send", packageName = "com.example.chat", x = 10, y = 20, radius = 56)
        val parked = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "read_window_tree",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
            metadata = buildJsonObject { put(ApprovalPoint.METADATA_KEY, point.toJson()) },
        )
        val id = rig.newChat(
            listOf(UIMessage.user("what is on screen"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(parked))),
        )
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true, scope = ChatService.ApprovalScope.Always) }
        rig.awaitIdle(id)
        assertTrue("an 8-hour grant for that app", rig.awaitStore { "com.example.chat" in prefs.currentScreenPackageGrants() })
        assertFalse("never the tool in every app", "read_window_tree" in rig.drive { prefs.current() })
    }

    @Test
    fun `an approval whose resume fails ends the long task`() {
        val rig = rigWith(asking("send_note"))
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"))
        val id = rig.newChat()
        rig.service.startLongTask(id, minutes = 30, capUsd = null)
        rig.awaitValue { rig.service.longTasks.value[id] }
        rig.send(id, "send it")
        rig.awaitPending(id)
        // The resume cannot start: the chat's provider was switched off meanwhile.
        rig.drive {
            rig.settings.update { s -> s.copy(providers = s.providers.map { (it as ProviderSetting.OpenAI).copy(enabled = false) }) }
        }
        rig.awaitValue { rig.settings.settingsFlow.value.providers.takeIf { list -> list.none { it.enabled } } }
        val errorsBefore = rig.service.errorCount()
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitValue { rig.service.errors.value.drop(errorsBefore).firstOrNull { it.conversationId == id } }
        assertFalse("the task (and its shell grant) ended", rig.service.longTasks.value.containsKey(id))
    }

    @Test
    fun `the boot sweep leaves a chat open in this process alone and closes the sessions it opened`() {
        val rig = rigWith(asking("send_note"))
        // Each chat gets its own messages (ids are unique across chats).
        fun waiting() = listOf(
            UIMessage.user("send it"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(toolCallId = "call-1", toolName = "send_note", input = "{}", approvalState = ToolApprovalState.Pending),
                ),
            ),
        )
        val open = rig.newChat(waiting())
        val closed = rig.newChat(waiting())
        rig.drive { rig.service.dropSession(closed) }
        val openSession = rig.service.sessions[open] ?: error("the open chat has no session")
        // Not held by anything, so only the sweep's own skip keeps it.
        assertFalse(openSession.isInUse)

        rig.drive { rig.service.repairOrphanedPendingToolsOnBoot() }

        assertSame("a chat open in this process is skipped", openSession, rig.service.sessions[open])
        assertFalse("the session the sweep opened is closed again", rig.service.sessions.containsKey(closed))
        val card = rig.persisted(closed)!!.currentMessages.flatMap { it.getTools() }.single()
        assertTrue("his card still waits for him", card.isPending)
    }

    @Test
    fun `a re-run marks the call started before it runs`() {
        val runs = AtomicInteger()
        val stampSeenByRerun = AtomicReference<Long?>()
        var chat: Uuid? = null
        lateinit var engine: ChatEngineRig
        // A classified read: it runs unasked.
        val probe = Tool(
            name = "get_time_info",
            description = "test tool",
            needsApproval = { false },
            execute = {
                if (runs.incrementAndGet() == 2) {
                    stampSeenByRerun.set(
                        engine.service.getConversationFlow(chat!!).value.currentMessages
                            .flatMap { it.getTools() }.single().executionStartedAt,
                    )
                }
                listOf(UIMessagePart.Text("12:00"))
            },
        )
        val rig = rigWith(probe).also { engine = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}"), reply("it is noon"))
        val id = rig.newChat().also { chat = it }
        rig.send(id, "what time is it")
        rig.awaitIdle(id)
        assertEquals(1, runs.get())
        val before = System.currentTimeMillis()
        val result = rig.drive { rig.service.rerunTool(id, "call-1") }
        assertEquals(ChatService.RerunToolResult.Success, result)
        val stamp = stampSeenByRerun.get() ?: error("the re-run did not run the tool")
        assertTrue("the re-run's own mark was saved before the tool ran ($stamp < $before)", stamp >= before)
    }
}
