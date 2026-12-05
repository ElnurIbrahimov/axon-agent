package me.rerere.rikkahub.service.chat

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group E fix round 3: calls that are his alone whatever they read (PRESENCE_ONLY). Reading his
 * other chats (O5) and authoring his automation (O6) fail with not_present in a turn he is not
 * present for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PresenceOnlyToolsTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    private fun Conversation.calls() = currentMessages.flatMap { it.getTools() }

    private fun ChatEngineRig.finish(id: Uuid, done: String): Conversation {
        val chat = awaitState(id, timeoutMs = 10_000) { c ->
            c.calls().any { it.approvalState is ToolApprovalState.Pending } || c.currentMessages.lastOrNull()?.toText()?.contains(done) == true
        }
        awaitIdle(id, timeoutMs = 10_000)
        return chat
    }

    @Test
    fun conversationSearchRefusedInGroupTurn() {
        // READ_ONLY, so it would run with no card at all, YOLO or not.
        val rig = ChatEngineRig(
            listOf(Tool(name = "conversation_search", description = "test tool", execute = { ran += "conversation_search"; listOf(UIMessagePart.Text("""{"hits":[]}""")) })),
        ).also { rig = it }
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "conversation_search", """{"query":"bank"}"""), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("search his chats for bank")), ownerTyped = true, notPresent = true)
        val chat = rig.finish(id, "done")
        assertEquals("NOT_PRESENT", (chat.calls().single().approvalState as? ToolApprovalState.Denied)?.source?.name)
        assertTrue(ran.isEmpty())
    }

    /**
     * Fix round 3, O6: only he can author his automation. A job made in someone else's turn would run
     * as his own job (his assistant, the unattended reads), so schedule_job there is refused before
     * anything is written. The real tool, over the rig's database and scheduler.
     */
    private fun scheduleRig(yolo: Boolean): ChatEngineRig {
        var real: Tool? = null
        val wrapper = Tool(name = "schedule_job", description = "test tool", execute = { input -> real!!.execute(input) })
        val rig = ChatEngineRig(listOf(wrapper)).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(yolo) }
        real = me.rerere.rikkahub.data.ai.tools.local.scheduleJobTool(
            rig.koin.get(),
            rig.koin.get(),
            currentAssistantId = { rig.settings.settingsFlow.value.assistantId.toString() },
            knownToolNamesProvider = { emptyList() },
        )
        return rig
    }

    private val nightlyJob = """{"name":"Nightly","mode":"llm","prompt":"say hi","schedule_type":"cron","cron_expression":"0 8 * * *"}"""

    private fun ChatEngineRig.jobs() = drive { koin.get<me.rerere.rikkahub.data.repository.ScheduledJobRepository>().getAll() }

    @Test
    fun scheduleJobRefusedInGroupTurn() {
        val rig = scheduleRig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "schedule_job", nightlyJob), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("schedule a nightly job for him")), ownerTyped = true, notPresent = true)
        val chat = rig.finish(id, "done")
        assertEquals("NOT_PRESENT", (chat.calls().single().approvalState as? ToolApprovalState.Denied)?.source?.name)
        assertTrue("no job row is written", rig.jobs().isEmpty())
    }

    @Test
    fun scheduleJobStillWorksInApp() {
        val rig = scheduleRig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "schedule_job", nightlyJob), reply("done"))
        rig.send(id, "schedule a nightly job")
        val chat = rig.finish(id, "done")
        val call = chat.calls().single()
        assertEquals("${call.approvalState} ${call.output}", listOf("Nightly"), rig.jobs().map { it.name })
    }

    /**
     * T5: his calendar is edited only in a turn he is present for. In a group turn each calendar
     * edit is refused with not_present before any card, even with YOLO on, and never runs.
     */
    @Test
    fun calendarEditsRefusedInGroupTurnUnderYolo() {
        val calls = listOf(
            "calendar_add_event" to """{"title":"x","start":"2026-12-07T10:00"}""",
            "calendar_update_event" to """{"event_id":7,"title":"x"}""",
            "calendar_delete_event" to """{"event_id":7}""",
        )
        val rig = ChatEngineRig(
            calls.map { (name, _) -> Tool(name = name, description = "test tool", execute = { ran += name; listOf(UIMessagePart.Text("""{"ok":true}""")) }) },
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(true) }
        for ((name, args) in calls) {
            val id = rig.newChat()
            rig.provider.script(MODEL_ID, toolCall("call-1", name, args), reply("done"))
            rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("change his calendar")), ownerTyped = true, notPresent = true)
            val chat = rig.finish(id, "done")
            assertEquals(name, "NOT_PRESENT", (chat.calls().single().approvalState as? ToolApprovalState.Denied)?.source?.name)
            assertTrue("$name never ran", ran.isEmpty())
        }
    }

    /**
     * T fix round 1, I2/m7: in his own chat, "Allow in this chat" covers a calendar change but never
     * a calendar delete, which has no undo: the delete asks again.
     */
    @Test
    fun aChatGrantCoversACalendarChangeButNeverADelete() {
        val rig = ChatEngineRig(
            listOf("calendar_update_event", "calendar_delete_event").map { name ->
                Tool(name = name, description = "test tool", execute = { ran += name; listOf(UIMessagePart.Text("""{"ok":true}""")) })
            },
        ).also { rig = it }
        val id = rig.newChat()
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(id, "calendar_update_event")
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(id, "calendar_delete_event")
        rig.provider.script(MODEL_ID, toolCall("call-1", "calendar_update_event", """{"event_id":7,"title":"x"}"""), reply("changed"))
        rig.send(id, "rename it")
        val changed = rig.finish(id, "changed")
        assertEquals("the chat grant covers a change", listOf("calendar_update_event"), ran.toList())
        rig.provider.script(MODEL_ID, toolCall("call-2", "calendar_delete_event", """{"event_id":7}"""), reply("deleted"))
        rig.send(id, "now delete it")
        val chat = rig.finish(id, "deleted")
        val delete = chat.calls().last { it.toolName == "calendar_delete_event" }
        assertTrue("the delete asks: ${delete.approvalState}", delete.approvalState is ToolApprovalState.Pending)
        assertEquals("the delete never ran", listOf("calendar_update_event"), ran.toList())
        assertTrue(changed.calls().isNotEmpty())
    }
}
