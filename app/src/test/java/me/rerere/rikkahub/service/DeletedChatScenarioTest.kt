package me.rerere.rikkahub.service

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.addVariant
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.ui.pages.chat.ChatDrawerVM
import kotlin.uuid.Uuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A chat he deleted stays deleted: nothing that finishes after the delete (a helper's result, a
 * team's join) starts a reply in it or brings it back as an empty "ghost".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeletedChatScenarioTest {

    private var rig: ChatEngineRig? = null
    private val viewModels = ViewModelStore()

    @After
    fun tearDown() {
        viewModels.clear()
        rig?.close()
    }

    private val binNote = ChatBinNote(ChatBinReason.DELETED, "Aura")

    private val rex = Assistant(name = "Rex")
    private val juno = Assistant(name = "Juno")

    private fun roomRig(): ChatEngineRig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno) }.also { rig = it }

    /** The drawer's view model, which deletes a chat and undoes the delete. */
    private fun drawer(rig: ChatEngineRig): ChatDrawerVM = ViewModelProvider(
        viewModels,
        viewModelFactory {
            initializer {
                ChatDrawerVM(rig.app, rig.settings, rig.repo, rig.koin.get(), rig.service, SavedStateHandle(), rig.koin.get(), rig.koin.get())
            }
        },
    )[ChatDrawerVM::class.java]

    /** A room of Rex and Juno (its host answers) called "Trip planning" in the folder "Trips", holding one answered message. */
    private fun room(rig: ChatEngineRig): Uuid {
        val id = rig.newChat(listOf(UIMessage.user("Where do we meet?"), UIMessage.assistant("Baku or Gabala.")))
        rig.drive {
            val host = rig.service.getConversationFlow(id).value.assistantId
            val folder = rig.koin.get<FolderRepository>().createFolder(host, "Trips")
            rig.service.updateConversationState(id) {
                it.copy(
                    title = "Trip planning", folderId = folder.id,
                    roomMode = RoomMode.MENTION, roomHostId = host, participants = listOf(rex.id, juno.id),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** Deletes [id] through the drawer while its reply waits at the gate, and lets the turn's cancellation finish. */
    private fun deleteMidReply(rig: ChatEngineRig, vm: ChatDrawerVM, id: Uuid) {
        rig.send(id, "Any news?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        assertTrue(rig.drive { vm.deleteChat(rig.service.getConversationFlow(id).value) })
        rig.drive(timeoutMs = 10_000) {
            while (rig.provider.cancelled.isEmpty() || id in rig.service.generatingConversationIds()) delay(10)
            // The turn's completion runs after its job is cancelled.
            delay(500)
        }
    }

    @Test
    fun `Undo of a chat deleted mid-reply brings it back whole, once, from the bin`() {
        val rig = roomRig()
        rig.provider.script(MODEL_ID, reply("Let me check the trains", pauseAfterChunk = 1), *Array(4) { reply("{}") })
        val vm = drawer(rig)
        val id = room(rig)
        // A regenerated reply: its first version keeps its own later messages, stashed.
        rig.drive {
            rig.service.updateConversationState(id) {
                it.copy(messageNodes = it.messageNodes + listOf(UIMessage.user("And the hotel?"), UIMessage.assistant("The Ritz.")).map { m -> MessageNode.of(m) })
                    .addVariant(1, UIMessage.assistant("Gabala, for the mountains."))
            }
            rig.service.persistLiveState(id)
        }
        val host = rig.persisted(id)!!.assistantId
        val folder = rig.persisted(id)!!.folderId

        deleteMidReply(rig, vm, id)
        assertNull(rig.persisted(id))
        assertNotNull("the bin holds it until the restore", rig.drive { rig.repo.binHeader(id) })

        var restored = false
        rig.drive { vm.undoDelete { restored = true } }
        rig.drive(timeoutMs = 10_000) { while (!restored) delay(10) }

        val back = rig.persisted(id)!!
        assertEquals("Trip planning", back.title)
        assertEquals(host, back.assistantId)
        assertEquals(listOf(rex.id, juno.id), back.participants)
        assertEquals(RoomMode.MENTION, back.roomMode)
        assertEquals(host, back.roomHostId)
        assertEquals(folder, back.folderId)
        val texts = back.currentMessages.map { it.toText() }
        assertEquals(texts.toString(), 1, texts.count { it == "Any news?" })
        assertEquals(texts.toString(), 1, texts.count { it == "Where do we meet?" })
        assertEquals("no message twice", back.messageNodes.size, back.messageNodes.map { it.currentMessage.id }.toSet().size)
        val versions = back.messageNodes[1]
        assertEquals(listOf("Baku or Gabala.", "Gabala, for the mountains."), versions.messages.map { it.toText() })
        assertEquals(
            "the first version's later messages come back with it",
            listOf("And the hotel?", "The Ritz."),
            versions.branches[versions.messages[0].id].orEmpty().map { it.currentMessage.toText() },
        )
        assertNull("the bin entry went with the restore", rig.drive { rig.repo.binHeader(id) })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the stopped turn of a chat deleted mid-reply opens no new session for it`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Let me check the trains", pauseAfterChunk = 1))
        val vm = drawer(rig)
        val id = rig.newChat(listOf(UIMessage.user("Where do we meet?"), UIMessage.assistant("Baku or Gabala.")))

        deleteMidReply(rig, vm, id)

        assertFalse("no empty session stands in for the deleted chat", rig.service.sessions.containsKey(id))
        assertNull(rig.persisted(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a Continue stopped by deleting its chat opens no new session for it`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply(" and the rest of the plan", pauseAfterChunk = 1))
        val vm = drawer(rig)
        val cut = UIMessage.assistant("The first half").copy(stopReason = "truncated")
        val id = rig.newChat(listOf(UIMessage.user("Plan the trip"), cut))
        rig.drive { rig.service.continueAtMessage(id, cut) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)

        assertTrue(rig.drive { vm.deleteChat(rig.service.getConversationFlow(id).value) })
        rig.drive(timeoutMs = 10_000) {
            while (rig.provider.cancelled.isEmpty() || id in rig.service.generatingConversationIds()) delay(10)
            delay(500)
        }

        assertFalse("no empty session stands in for the deleted chat", rig.service.sessions.containsKey(id))
        assertNull(rig.persisted(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a background team's result for a deleted chat starts no reply, opens no session and saves nothing`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("Find me a hotel in Baku"), UIMessage.assistant("Two helpers are on it.")))
        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value, binNote) }

        // The team's join posts its members' results after the chat is gone.
        val results = listOf<UIMessagePart>(
            UIMessagePart.SubAgentResult(runId = "r1", label = "Hotels", status = "SUCCEEDED", result = "The Ritz"),
            UIMessagePart.SubAgentResult(runId = "r2", label = "Prices", status = "SUCCEEDED", result = "200 AZN"),
        )
        rig.drive { rig.service.sendMessage(id, results) }
        rig.drive { delay(500) }

        assertEquals("no reply starts", 0, rig.provider.requests.size)
        assertFalse("no session is opened for it", rig.service.sessions.containsKey(id))
        assertNull("nothing is saved", rig.persisted(id))
        assertNotNull("its bin entry is still there", rig.drive { rig.repo.binHeader(id) })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the daily brief does not reuse a deleted chat, even with a session left over`() {
        val rig = ChatEngineRig().also { rig = it }
        val kept = rig.newChat(listOf(UIMessage.user("Brief me"), UIMessage.assistant("Good morning: two meetings.")))
        val deleted = rig.newChat(listOf(UIMessage.user("Brief me"), UIMessage.assistant("Good morning: one meeting.")))
        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(deleted).value, binNote) }
        // Something read the gone chat after the delete and left a session holding its messages.
        rig.drive {
            rig.service.updateConversationState(deleted) {
                it.copy(messageNodes = listOf(UIMessage.user("Brief me"), UIMessage.assistant("Good morning: one meeting.")).map { m -> MessageNode.of(m) })
            }
        }
        assertTrue("the leftover session is there", rig.service.sessions.containsKey(deleted))

        assertNull("a deleted chat is never reused", rig.drive { briefChatNow(rig.service, rig.repo, deleted) })
        assertEquals("a live one still is", kept, rig.drive { briefChatNow(rig.service, rig.repo, kept) }?.id)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a second delete of a binned chat leaves its files and board, and Restore finds them`() {
        val rig = ChatEngineRig().also { rig = it }
        val photo = java.io.File(rig.app.filesDir, "upload/second-delete.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val url = android.net.Uri.fromFile(photo).toString()
        assertTrue(url, url.startsWith("file://"))
        val id = rig.newChat(
            listOf(
                UIMessage(role = me.rerere.ai.core.MessageRole.USER, parts = listOf(UIMessagePart.Text("Our hotel"), UIMessagePart.Image(url))),
                UIMessage.assistant("Nice view."),
            ),
        )
        rig.drive {
            rig.db.roomTaskDao().upsert(
                me.rerere.rikkahub.data.db.entity.RoomTaskEntity(
                    id = "task-1", conversationId = id.toString(), title = "Book it", status = "open", createdAtMs = 1, updatedAtMs = 1,
                ),
            )
        }
        // The phone's chat page still shows the chat after the web companion deleted it.
        val stale = rig.persisted(id)!!
        rig.drive { rig.service.deleteConversation(stale, binNote) }
        assertTrue(photo.exists())

        rig.drive { rig.service.deleteConversation(stale, binNote) }

        assertTrue("the bin entry still needs the photo", photo.exists())
        assertEquals("and its board", 1, rig.drive { rig.db.roomTaskDao().boardOnce(id.toString()) }.size)
        val back = rig.drive { rig.service.restoreFromBin(id) }
        assertEquals(id, back)
        val restored = rig.persisted(id)!!
        assertTrue(restored.fileUrls.toString(), url in restored.fileUrls)
        assertTrue("the restored chat finds its photo", photo.exists())
        assertEquals(1, rig.drive { rig.db.roomTaskDao().boardOnce(id.toString()) }.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a research report for a chat deleted while it waited posts nothing`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Let me check the trains", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(UIMessage.user("Research Baku hotels"), UIMessage.assistant("Started.")))
        rig.send(id, "Any news?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        // The report waits for the reply being written; the chat is deleted meanwhile.
        val report = UIMessage.assistant("Research report: three hotels near the old town.")
        val posting = rig.scope.async { postResearchReport(rig.service, rig.repo, id, report, replyWaitMs = 10_000) }
        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value, binNote) }
        rig.drive(timeoutMs = 10_000) { posting.await() }

        val live = rig.service.peekConversationState(id)?.currentMessages.orEmpty()
        assertFalse("no session holds the report", live.any { it.toText() == report.toText() })
        assertNull(rig.persisted(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `Undo waits for the deleted chat's stopped turn, so it writes nothing over the restored chat`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Let me check the trains", pauseAfterChunk = 1))
        val vm = drawer(rig)
        val id = rig.newChat(listOf(UIMessage.user("Where do we meet?"), UIMessage.assistant("Baku or Gabala.")))
        rig.drive {
            rig.service.updateConversationState(id) { it.copy(title = "Trip planning") }
            rig.service.persistLiveState(id)
        }
        rig.send(id, "Any news?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        // Its stop takes a while (a command's grace period), and he taps Undo at once.
        rig.provider.stopDelayMs = 1_500
        assertTrue(rig.drive { vm.deleteChat(rig.service.getConversationFlow(id).value) })
        var restored = false
        var stopDoneFirst = false
        rig.drive {
            vm.undoDelete {
                stopDoneFirst = rig.provider.stopped.isNotEmpty()
                restored = true
            }
        }
        rig.drive(timeoutMs = 15_000) { while (!restored) delay(10) }
        rig.drive(timeoutMs = 10_000) { while (id in rig.service.generatingConversationIds()) delay(10) }
        rig.drive { delay(500) }

        assertTrue("the chat came back only after its stopped turn finished", stopDoneFirst)
        val back = rig.persisted(id)!!
        assertEquals("Trip planning", back.title)
        assertEquals(1, back.currentMessages.count { it.toText() == "Any news?" })
        assertEquals(1, back.currentMessages.count { it.toText() == "Where do we meet?" })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a machine delete leaves a file that a binned chat still uses`() {
        val rig = ChatEngineRig().also { rig = it }
        val photo = java.io.File(rig.app.filesDir, "upload/shared-photo.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(4, 5, 6))
        }
        val url = android.net.Uri.fromFile(photo).toString()
        fun withPhoto(text: String) = UIMessage(role = me.rerere.ai.core.MessageRole.USER, parts = listOf(UIMessagePart.Text(text), UIMessagePart.Image(url)))
        val binned = rig.newChat(listOf(withPhoto("Our hotel"), UIMessage.assistant("Nice view.")))
        rig.drive { rig.service.deleteConversation(rig.persisted(binned)!!, binNote) }
        val other = rig.newChat(listOf(withPhoto("The same photo"), UIMessage.assistant("Seen it.")))

        // A machine delete (no bin): a cleanup, a workflow, the web companion's hard delete.
        rig.drive { rig.service.deleteConversation(rig.persisted(other)!!) }

        assertTrue("the binned chat still needs the photo", photo.exists())
        assertEquals(binned, rig.drive { rig.service.restoreFromBin(binned) })
        assertTrue(url in rig.persisted(binned)!!.fileUrls)
        assertTrue(photo.exists())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** Sends [text] into [id] and waits (bounded) for the model to be asked; the number of requests so far. */
    private fun sendAndCountRequests(rig: ChatEngineRig, id: Uuid, text: String): Int {
        val before = rig.provider.requests.size
        rig.send(id, text)
        rig.drive(timeoutMs = 10_000) {
            var waited = 0
            while (rig.provider.requests.size == before && waited++ < 200) delay(10)
        }
        return rig.provider.requests.size - before
    }

    @Test
    fun `a chat deleted and then merged back from a backup replies and saves`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Still here."))
        val id = rig.newChat(listOf(UIMessage.user("Trip to Baku"), UIMessage.assistant("Booked.")))
        val backedUp = rig.persisted(id)!!
        rig.drive { rig.service.deleteConversation(backedUp, binNote) }

        // Later the same day he merges it back from last night's backup.
        rig.drive { rig.koin.get<me.rerere.rikkahub.data.sync.BackupBrowser>().writeBack(backedUp) }

        assertEquals("his message reaches the model", 1, sendAndCountRequests(rig, id, "Are we still going?"))
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals("Still here.", rig.persisted(id)!!.currentMessages.last().toText())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a failed assistant delete leaves its chats able to reply`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Still here."))
        val id = rig.newChat(listOf(UIMessage.user("Trip to Baku"), UIMessage.assistant("Booked.")))
        rig.newChat(listOf(UIMessage.user("Budget"), UIMessage.assistant("200 AZN.")))
        val assistant = rig.persisted(id)!!.assistantId
        // The delete's link purge fails, so its transaction rolls back and every chat stays.
        rig.drive { rig.db.openHelper.writableDatabase.execSQL("DROP TABLE cron_approvals") }
        val failed = rig.drive { runCatching { rig.service.deleteConversationsOfAssistant(assistant, binNote) }.isFailure }
        assertTrue("the delete failed", failed)
        assertNotNull(rig.persisted(id))

        assertEquals("his message reaches the model", 1, sendAndCountRequests(rig, id, "Are we still going?"))
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals("Still here.", rig.persisted(id)!!.currentMessages.last().toText())
    }
}
