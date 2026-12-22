package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.data.ai.memory.MAX_DELETED_FACTS_NAMED
import me.rerere.rikkahub.data.ai.memory.buildSummaryDistillationPrompt
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.MemoryRepository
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

/**
 * The memories read from a compaction summary after a delete. The model is told what he deleted, in the
 * call that is made anyway; the same fact is not saved again, a change to it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CompactionForgetScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `the call names what he deleted, and the change it reports is saved`() {
        val rig = ChatEngineRig(
            configure = { s ->
                s.copy(
                    fastModelId = s.chatModelId,
                    memoryExtractionEnabled = true,
                    assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) },
                )
            },
        ).also { rig = it }
        val pool = MemoryRepository.GLOBAL_MEMORY_ID
        val memories = rig.koin.get<MemoryRepository>()
        val id = rig.newChat()
        rig.drive { memories.deleteMemory(memories.addMemory(pool, "User pays for the GitHub Pro plan").id) }
        rig.provider.script(
            MODEL_ID,
            reply(
                """{"ops":[{"op":"add","content":"User pays for the GitHub Pro plan"},""" +
                    """{"op":"add","content":"User cancelled the GitHub Pro plan"}]}""",
            ),
        )

        rig.drive(timeoutMs = 20_000) {
            rig.service.aux.distillMemoriesFromCompaction(
                conversationId = id,
                assistant = rig.settings.settingsFlow.value.getCurrentAssistant(),
                summary = "He went through his subscriptions. He used to pay for the GitHub Pro plan and cancelled it this week, to save money.",
            )
        }

        val prompt = rig.provider.requests.single().messages.single().toText()
        assertTrue(prompt, prompt.contains("The user deleted these memories."))
        assertTrue(prompt, prompt.contains("\n- User pays for the GitHub Pro plan\n"))
        assertEquals(listOf("User cancelled the GitHub Pro plan"), rig.drive { memories.getMemoriesOfAssistant(pool) }.map { it.content })
    }

    @Test
    fun `the prompt names at most as many as the nightly build, and none when nothing was deleted`() {
        val prompt = buildSummaryDistillationPrompt("The summary.", deleted = (1..25).map { "User lives in city $it" })
        assertTrue(prompt, prompt.contains("- User lives in city $MAX_DELETED_FACTS_NAMED\n"))
        assertFalse(prompt, prompt.contains("city ${MAX_DELETED_FACTS_NAMED + 1}"))
        assertTrue("the summary still comes last", prompt.endsWith("Summary:\nThe summary."))
        assertFalse(buildSummaryDistillationPrompt("The summary.").contains("deleted"))
    }
}
