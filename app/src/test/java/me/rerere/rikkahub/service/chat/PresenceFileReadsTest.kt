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
 * Group E fix round 3, N6: presence is decided on the whole call (requiresPresence: name and
 * arguments), the same test ShellRisk.readsPersonalData uses. His files in shared storage and his
 * clipboard are his data: in a turn he is not present for, a read of them fails with not_present,
 * YOLO or not. A file in the workspace is not his personal data and still runs; in his own chat
 * the read still asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PresenceFileReadsTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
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
        val rig = ChatEngineRig(listOf(read("read_file"), read("list_files"), read("clipboard_tool"))).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(yolo) }
        return rig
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
    fun sharedFilesAndClipboardRefusedInGroupTurnUnderYolo() {
        val rig = rig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "read_file", """{"path":"/sdcard/x.txt"}"""),
            toolCall("call-2", "list_files", """{"path":"/sdcard/Download"}"""),
            toolCall("call-3", "clipboard_tool", """{"action":"read"}"""),
            reply("done"),
        )
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("read his files and clipboard")), ownerTyped = true, notPresent = true)
        val chat = rig.finish(id, "done")
        chat.calls().forEach { call ->
            assertEquals(call.toolName, "NOT_PRESENT", (call.approvalState as? ToolApprovalState.Denied)?.source?.name)
        }
        assertEquals(3, chat.calls().size)
        assertTrue("none ran: $ran", ran.isEmpty())
    }

    @Test
    fun workspaceFileStillRunsInGroupTurn() {
        val rig = rig(yolo = true)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "read_file", """{"path":"/data/user/0/me.rerere.rikkahub/files/workspaces/w1/notes.md"}"""), reply("done"))
        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("read the notes")), ownerTyped = true, notPresent = true)
        rig.finish(id, "done")
        assertEquals(listOf("read_file"), ran.toList())
    }

    @Test
    fun inAppSharedFileReadStillAsks() {
        val rig = rig(yolo = false)
        val id = rig.newChat()
        rig.provider.script(MODEL_ID, toolCall("call-1", "read_file", """{"path":"/sdcard/x.txt"}"""), reply("done"))
        rig.send(id, "read /sdcard/x.txt")
        val chat = rig.finish(id, "done")
        assertTrue("it asks him", chat.calls().single().approvalState is ToolApprovalState.Pending)
        assertTrue(ran.isEmpty())
    }
}
