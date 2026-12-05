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
 * D5: with several recalled memories, one fast-model call keeps only those that help with the
 * message; the reply's prompt carries those (and pinned rows) only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryRelevanceCheckTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun seededRig(): Pair<ChatEngineRig, Map<String, Int>> {
        val rig = ChatEngineRig { s ->
            s.copy(
                assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) },
                fastModelId = s.chatModelId,
            )
        }.also { rig = it }
        val memories = rig.koin.get<MemoryRepository>()
        val ids = HashMap<String, Int>()
        rig.drive {
            for (text in listOf(
                "The owner drinks green tea every morning",
                "The owner's favourite tea shop is on Nizami street",
                "The owner once spilled tea on a laptop",
                "The owner's sister sells tea cups online",
                "The owner thinks iced tea is too sweet",
            )) {
                ids[text] = memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, text).id
            }
        }
        return rig to ids
    }

    @Test
    fun `only the memories the check keeps reach the reply`() {
        val (rig, ids) = seededRig()
        val keep = ids.getValue("The owner drinks green tea every morning")
        rig.provider.script(MODEL_ID, reply("""{"keep": [$keep]}"""), reply("Green tea, as usual."))
        val id = rig.newChat()

        rig.send(id, "Which tea should I make this morning?")
        rig.awaitIdle(id)

        val requests = rig.provider.requests
        // The check, then the reply (a title call on the fast model may follow).
        assertTrue(requests.size.toString(), requests.size >= 2)
        val check = requests[0].messages.joinToString("\n") { it.toText() }
        assertTrue(check, check.contains("Memories:") && check.contains("iced tea"))
        val sent = requests[1].messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("green tea every morning"))
        assertFalse(sent, sent.contains("iced tea"))
        assertFalse(sent, sent.contains("spilled tea"))
    }

    @Test
    fun `an unreadable answer keeps everything recall found`() {
        val (rig, _) = seededRig()
        rig.provider.script(MODEL_ID, reply("They all look useful."), reply("Green tea."))
        val id = rig.newChat()

        rig.send(id, "Which tea should I make this morning?")
        rig.awaitIdle(id)

        val sent = rig.provider.requests[1].messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("green tea every morning"))
        assertTrue(sent, sent.contains("iced tea"))
    }
}
