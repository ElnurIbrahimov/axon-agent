package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R5.6: a pinned memory rides every prompt. A trivial turn ("ok", "thanks") skips recall, and
 * used to drop the pinned rows with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PinnedMemoryTrivialTurnTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a pinned memory reaches the model on an ok`() {
        val rig = ChatEngineRig { s ->
            s.copy(assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) })
        }.also { rig = it }
        val memories = rig.koin.get<MemoryRepository>()
        rig.drive {
            val pinned = memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner is allergic to penicillin")
            memories.setPinned(pinned.id, true)
            memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner likes green tea")
        }
        rig.provider.script(MODEL_ID, reply("Sure."))
        val id = rig.newChat()

        rig.send(id, "ok")
        rig.awaitIdle(id)

        val sent = rig.provider.requests.single().messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("allergic to penicillin"))
        assertFalse("an unpinned row stays out of a trivial turn", sent.contains("green tea"))
    }
}
