package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.memory.MemoryRelevance
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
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
import org.robolectric.shadows.ShadowLog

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

    private fun seededRig(configure: (Settings) -> Settings = { it }): Pair<ChatEngineRig, Map<String, Int>> {
        val rig = ChatEngineRig { s ->
            configure(
                s.copy(
                    assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) },
                    fastModelId = s.chatModelId,
                ),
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
    fun `the check runs without thinking`() {
        // A thinking fast model spent the check's 200 tokens or its 1.5 s on thinking.
        val (rig, ids) = seededRig { it.copy(fastModelReasoningLevel = ReasoningLevel.HIGH) }
        val keep = ids.getValue("The owner drinks green tea every morning")
        rig.provider.script(MODEL_ID, reply("""{"keep": [$keep]}"""), reply("Green tea, as usual."))
        val id = rig.newChat()

        rig.send(id, "Which tea should I make this morning?")
        rig.awaitIdle(id)

        val check = rig.provider.requests.first { r -> r.messages.any { it.toText().contains("Keep only the memories") } }
        assertEquals(ReasoningLevel.OFF, check.reasoningLevel)
    }

    @Test
    fun `stand-in rows are not sent to the check`() {
        // Nothing in the message matches a memory, and there are no embeddings: recall serves its
        // newest rows as stand-ins, which nothing matched, so a call to sort them out is not made.
        val (rig, _) = seededRig()
        rig.provider.script(MODEL_ID, reply("Pasta."))
        val id = rig.newChat()
        val skipped = MemoryRelevance.Counts.skippedStandIns.get()

        rig.send(id, "What should I cook?")
        rig.awaitIdle(id)

        assertTrue(
            "no check was asked: ${rig.provider.requests.map { it.streamed }}",
            rig.provider.requests.none { r -> r.messages.any { it.toText().contains("Keep only the memories") } },
        )
        assertEquals(skipped + 1, MemoryRelevance.Counts.skippedStandIns.get())
        assertTrue(rig.persisted(id)!!.currentMessages.last().toText().endsWith("Pasta."))
    }

    @Test
    fun `a check that does not answer in time is logged and counted, and recall stays as found`() {
        val (rig, _) = seededRig()
        // The check's answer never comes within its time.
        rig.provider.script(
            MODEL_ID,
            GatedScriptedProvider.Step.Reply(UIMessage.assistant("""{"keep": []}"""), pauseAfterChunk = 0),
            reply("Green tea."),
        )
        val id = rig.newChat()
        val timeouts = MemoryRelevance.Counts.timeouts.get()
        ShadowLog.clear()

        rig.send(id, "Which tea should I make this morning?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(timeouts + 1, MemoryRelevance.Counts.timeouts.get())
        assertTrue(
            "a line says so",
            ShadowLog.getLogsForTag("ChatService").any { it.msg.contains("memory relevance check timed out") },
        )
        val sent = rig.provider.requests.last { it.streamed }.messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("green tea every morning") && sent.contains("iced tea"))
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
