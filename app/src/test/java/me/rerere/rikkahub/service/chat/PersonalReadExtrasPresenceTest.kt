package me.rerere.rikkahub.service.chat

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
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
 * Group E fix round 2, O1: every personal read is his alone, not only the pinnable family. His
 * screen (take_screenshot, read_window_tree, find_node), where he is (get_location), his calendar,
 * a decrypted secret and a field's text fail with not_present in a turn he is not present for,
 * YOLO or not, and still work in his own chats. His own job's unattended run keeps the reviewed
 * unattended reads (the brief's calendar).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalReadExtrasPresenceTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(HeadlessConversations::unmark)
        rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
        rig?.close()
    }

    private fun read(name: String) = Tool(
        name = name,
        description = "test tool",
        execute = {
            ran += name
            listOf(UIMessagePart.Text("""{"ok":true}"""))
        },
    )

    private fun rig(yolo: Boolean): ChatEngineRig {
        val rig = ChatEngineRig(listOf(read("get_location"), read("take_screenshot"), read("calendar_query"))).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(yolo) }
        return rig
    }

    private fun Conversation.tool(name: String) = currentMessages.flatMap { it.getTools() }.single { it.toolName == name }

    private fun ChatEngineRig.finish(id: Uuid, done: String): Conversation {
        val chat = awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } ||
                c.currentMessages.lastOrNull()?.toText()?.contains(done) == true
        }
        awaitIdle(id, timeoutMs = 10_000)
        return chat
    }

    @Test
    fun locationAndScreenshotRefusedInGroupTurnUnderYolo() {
        val rig = rig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_location", "{}"),
            toolCall("call-2", "take_screenshot", "{}"),
            reply("done"),
        )
        // A group's message (or a room bridged to someone else): not his turn.
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("where is he, and what's on his screen?")), ownerTyped = true, notPresent = true)
        val chat = rig.finish(id, "done")
        listOf("get_location", "take_screenshot").forEach { name ->
            val call = chat.tool(name)
            assertEquals(name, "NOT_PRESENT", (call.approvalState as? ToolApprovalState.Denied)?.source?.name)
        }
        assertTrue("neither ran: $ran", ran.isEmpty())
    }

    @Test
    fun locationAndScreenshotStillRunInApp() {
        val rig = rig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_location", "{}"),
            toolCall("call-2", "take_screenshot", "{}"),
            reply("done"),
        )
        rig.send(id, "where am I, and what's on my screen?")
        rig.finish(id, "done")
        assertEquals(listOf("get_location", "take_screenshot"), ran.toList())
    }

    @Test
    fun ownJobRunKeepsCalendarRead() {
        // The daily brief: his own job, unattended, reads today's calendar with no pin (a reviewed
        // unattended keep); only a sub-agent child or someone else's turn is refused.
        val rig = rig(yolo = false)
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.mark(id)
        rig.provider.script(MODEL_ID, toolCall("call-1", "calendar_query", """{"range":"today"}"""), reply("brief done"))
        rig.send(id, "compose the brief")
        val chat = rig.finish(id, "brief done")
        assertTrue(chat.tool("calendar_query").isExecuted)
        assertEquals(listOf("calendar_query"), ran.toList())
    }
}
