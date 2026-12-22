package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A cloud chat sends each earlier user message again with the context block it was sent with
 * (UIMessage.sentContext). A memory he deleted kept riding those blocks in every later request of
 * an open chat. Now a turn whose kept blocks carry a memory that is gone drops them all, once, and
 * the newest message carries a new base; with every memory still there the blocks go out as they
 * went out. The profile in a block has no id: a block built before the profile lost a deleted memory
 * goes the same way, once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeletedMemoryContextScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun rig() = ChatEngineRig(
        configure = { s ->
            s.copy(
                enablePlanningPass = false,
                memoryExtractionEnabled = false,
                assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) },
            )
        },
    ).also { rig = it; it.companionInMemory() }

    /** Two pinned memories (a pinned row rides every prompt); the first one's id. */
    private fun ChatEngineRig.twoMemories(): Int {
        val memories = koin.get<MemoryRepository>()
        return drive {
            val first = memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner is allergic to penicillin")
            memories.setPinned(first.id, true)
            val second = memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner likes green tea")
            memories.setPinned(second.id, true)
            first.id
        }
    }

    private fun ChatEngineRig.chatRequests() = provider.requests.filter { it.streamed }.map { it.messages }

    private fun List<UIMessage>.text() = joinToString("\n") { it.toText() }

    private fun List<UIMessage>.occurrences(text: String): Int = text().windowed(text.length).count { it == text }

    private fun List<UIMessage>.sentText(question: String) =
        last { it.role == MessageRole.USER && !it.isSynthetic && it.toText().endsWith(question) }.toText()

    @Test
    fun `a memory deleted after its block went out is not sent again`() {
        val rig = rig()
        val deleted = rig.twoMemories()
        rig.provider.script(MODEL_ID, reply("Answer one"), reply("Answer two"))
        val id = rig.newChat()

        rig.send(id, "first question")
        rig.awaitIdle(id)
        assertTrue("turn one carried it", rig.chatRequests().single().sentText("first question").contains("allergic to penicillin"))
        rig.drive { rig.koin.get<MemoryRepository>().deleteMemory(deleted) }
        rig.send(id, "second question")
        rig.awaitIdle(id)

        val turn2 = rig.chatRequests().last()
        assertEquals("the deleted memory is in no block of the request", 0, turn2.occurrences("allergic to penicillin"))
        assertTrue("the newest message carries a new base", turn2.sentText("second question").contains("likes green tea"))
        assertEquals(1, turn2.occurrences("likes green tea"))
        val saved = rig.persisted(id)!!.currentMessages
        assertNull("the first question keeps no block", saved.first { it.toText() == "first question" }.sentContext)
        assertEquals(true, saved.first { it.toText() == "second question" }.sentContext?.base)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chat that sent the old profile sends a new block once and is stable again`() {
        val rig = rig()
        val memories = rig.koin.get<MemoryRepository>()
        val pool = MemoryRepository.GLOBAL_MEMORY_ID
        val moving = rig.drive {
            val tea = memories.addMemory(pool, "The owner likes green tea")
            memories.setPinned(tea.id, true)
            // Archived: no turn carries the row itself, so only the profile tells the model.
            val row = memories.addMemory(pool, "The owner is moving to Munich")
            memories.setArchived(row.id, true)
            memories.setUserProfile(pool, "Speaks three languages. Is moving to Munich.")
            row.id
        }
        rig.provider.script(MODEL_ID, reply("Answer one"), reply("Answer two"), reply("Answer three"))
        val id = rig.newChat()

        rig.send(id, "first question")
        rig.awaitIdle(id)
        val turn1 = rig.chatRequests().single()
        assertTrue("turn one carried the profile", turn1.sentText("first question").contains("Is moving to Munich."))
        assertEquals("and not the memory", 0, turn1.occurrences("The owner is moving to Munich"))

        rig.drive { memories.deleteMemory(moving) }
        rig.send(id, "second question")
        rig.awaitIdle(id)
        val turn2 = rig.chatRequests().last()
        assertEquals("the deleted memory is nowhere in the request", 0, turn2.occurrences("Munich"))
        assertTrue("the rest of the profile is", turn2.sentText("second question").contains("Speaks three languages."))
        val saved = rig.persisted(id)!!.currentMessages
        assertNull("the first question keeps no block", saved.first { it.toText() == "first question" }.sentContext)
        val base = saved.first { it.toText() == "second question" }.sentContext!!
        assertTrue(base.base)

        rig.send(id, "third question")
        rig.awaitIdle(id)
        val turn3 = rig.chatRequests().last()
        assertEquals("the second question goes out byte for byte", turn2.sentText("second question"), turn3.sentText("second question"))
        assertEquals("and keeps its block", base, rig.persisted(id)!!.currentMessages.first { it.toText() == "second question" }.sentContext)
        assertEquals("the profile is sent once", 1, turn3.occurrences("Speaks three languages."))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with every carried memory still there the earlier block goes out as it went out`() {
        val rig = rig()
        rig.twoMemories()
        rig.provider.script(MODEL_ID, reply("Answer one"), reply("Answer two"))
        val id = rig.newChat()

        rig.send(id, "first question")
        rig.awaitIdle(id)
        rig.send(id, "second question")
        rig.awaitIdle(id)

        val (turn1, turn2) = rig.chatRequests()
        assertEquals("the first question goes out again byte for byte", turn1.sentText("first question"), turn2.sentText("first question"))
        assertEquals("each memory once", 1, turn2.occurrences("allergic to penicillin"))
        assertFalse("the new message carries no memory again", turn2.sentText("second question").contains("green tea"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
