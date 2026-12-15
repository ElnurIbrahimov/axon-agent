package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import kotlin.uuid.Uuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Deleting an assistant read every message of every one of its chats into memory at once, and
 * removed the assistant and its memories before its chats: a crash midway left chats under an
 * assistant no list showed, never retried. Now its chats go one by one (each into "Recently
 * deleted"), then its memories, then the record of the deletion, which a restart finishes from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantDeletionTest {

    private val helper = Assistant(name = "Helper")
    private lateinit var rig: ChatEngineRig
    private lateinit var chats: List<Uuid>

    @Before
    fun setUp() {
        rig = ChatEngineRig(recordQueries = true) { s -> s.copy(assistants = s.assistants + helper) }
        val home = rig.settings.settingsFlow.value.assistantId
        rig.drive {
            rig.settings.update { it.copy(assistantId = helper.id) }
            while (rig.settings.settingsFlow.value.assistantId != helper.id) delay(10)
        }
        chats = listOf(
            rig.newChat(listOf(UIMessage.user("What goes in the garden first?"), UIMessage.assistant("Peas, then beans."))),
            rig.newChat(listOf(UIMessage.user("When do the beans go in?"), UIMessage.assistant("A week after the peas."))),
        )
        rig.drive {
            rig.settings.update { it.copy(assistantId = home) }
            memories().addMemory(helper.id.toString(), "Sam sows peas before beans")
            memories().addMemory(MemoryRepository.profileScopeOf(helper.id.toString()), "Sam gardens on weekends")
        }
        chats.forEach { assertEquals("the chats are the helper's", helper.id, rig.persisted(it)!!.assistantId) }
    }

    @After
    fun tearDown() {
        record().delete()
        rig.close()
    }

    @Test
    fun `its chats go one by one into the bin, then its memories, then the record`() {
        val deletion = deletion()
        rig.drive { deletion.begin(helper) }
        assertTrue("recorded before anything goes", record().isFile)
        rig.queries.clear()

        rig.drive(timeoutMs = 10_000) { deletion.finish(helper) }

        assertTrue(
            "each chat read its own messages: ${rig.queries.size} statements",
            rig.queries.any { "FROM message_node WHERE conversation_id = ?" in it },
        )
        assertTrue(
            "no read of every chat's messages at once",
            rig.queries.none { "FROM message_node WHERE conversation_id IN (" in it },
        )
        chats.forEach { assertNull(rig.persisted(it)) }
        val binned = rig.drive { rig.repo.observeBin().first() }
        assertEquals(chats.map { it.toString() }.toSet(), binned.map { it.conversationId }.toSet())
        assertTrue(binned.all { it.reason == ChatBinReason.ASSISTANT_DELETED.wire && it.assistantName == "Helper" })
        assertEquals(0, memoriesLeft())
        assertFalse("the record goes last", record().exists())
    }

    @Test
    fun `a deletion cut short finishes at the next start`() {
        val first = deletion()
        rig.drive {
            first.begin(helper)
            rig.settings.update { s -> s.copy(assistants = s.assistants.filter { it.id != helper.id }) }
        }
        // A chat's delete fails midway (its transaction rolls back), as a crash would cut it.
        rig.drive { rig.db.openHelper.writableDatabase.execSQL("ALTER TABLE cron_approvals RENAME TO cron_approvals_away") }
        val failed = rig.drive(timeoutMs = 10_000) { runCatching { first.finish(helper) }.isFailure }

        assertTrue(failed)
        assertNotNull("the chat stays where it was", rig.persisted(chats.first()))
        assertEquals("memories wait for the chats", 2, memoriesLeft())
        assertTrue("the record stays for the next start", record().isFile)

        rig.drive { rig.db.openHelper.writableDatabase.execSQL("ALTER TABLE cron_approvals_away RENAME TO cron_approvals") }
        // The next start, in a new process: nothing of this deletion is live any more.
        rig.drive(timeoutMs = 10_000) { deletion().resumePending() }

        chats.forEach { assertNull(rig.persisted(it)) }
        assertEquals(2, rig.drive { rig.repo.observeBin().first() }.size)
        assertEquals(0, memoriesLeft())
        assertFalse(record().exists())
    }

    @Test
    fun `a start-up resume leaves a deletion still in its undo window alone`() {
        val deletion = deletion()
        rig.drive {
            deletion.begin(helper)
            rig.settings.update { s -> s.copy(assistants = s.assistants.filter { it.id != helper.id }) }
            deletion.resumePending()
        }

        chats.forEach { assertNotNull(rig.persisted(it)) }
        assertEquals(2, memoriesLeft())
        assertTrue(record().isFile)
    }

    @Test
    fun `an undo whose record outlived it only drops the record`() {
        rig.drive { deletion().begin(helper) }

        // The assistant is still listed (the undo put it back) when the next start looks.
        rig.drive { deletion().resumePending() }

        chats.forEach { assertNotNull(rig.persisted(it)) }
        assertEquals(2, memoriesLeft())
        assertFalse(record().exists())
    }

    private fun deletion() = AssistantDeletion(rig.app, rig.settings, rig.service, rig.koin.get(), rig.koin.get())

    private fun memories(): MemoryRepository = rig.koin.get()

    private fun memoriesLeft(): Int = rig.drive {
        memories().getMemoriesOfAssistant(helper.id.toString()).size +
            memories().getMemoriesOfAssistant(MemoryRepository.profileScopeOf(helper.id.toString())).size
    }

    private fun record() = File(rig.app.noBackupFilesDir, AssistantDeletion.FILE_NAME)
}
