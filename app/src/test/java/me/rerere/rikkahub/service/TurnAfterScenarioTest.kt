package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The helper calls around a turn: the check of what recall found, the plain words on a shell command
 * that waits, the title, the extraction. What a run may do there is decided while it runs, not when
 * the call goes out: the worker behind an unattended run takes its marks off the moment the reply is
 * done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnAfterScenarioTest {

    private var rig: ChatEngineRig? = null
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(HeadlessConversations::unmark)
        rig?.close()
    }

    private val fast = Model(modelId = "rig-fast", displayName = "Fast", tools = setOf(BuiltInTools.Search))

    /** Both models search the web on the provider's side, outside every check of the app. */
    private fun newRig(
        answer: (String) -> String? = GatedScriptedProvider.Companion::afterTheTurn,
        tools: List<Tool> = emptyList(),
        configure: (Settings) -> Settings,
    ) =
        ChatEngineRig(tools) { s ->
            configure(
                s.copy(
                    providers = s.providers.map { p ->
                        (p as ProviderSetting.OpenAI).copy(models = p.models.map { it.copy(tools = setOf(BuiltInTools.Search)) } + fast)
                    },
                    fastModelId = fast.id,
                    enablePlanningPass = false,
                ),
            )
        }.also {
            rig = it
            it.provider.sideAnswer = answer
        }

    private fun GatedScriptedProvider.Recorded.text(): String = messages.joinToString("\n") { it.toText() }

    private fun ChatEngineRig.extractions() = provider.sideRequests.filter { "\nExchange:\n" in it.text() }

    private val teaMemories = listOf(
        "The owner drinks green tea every morning",
        "The owner's favourite tea shop is on Nizami street",
        "The owner once spilled tea on a laptop",
        "The owner's sister sells tea cups online",
        "The owner thinks iced tea is too sweet",
    )

    private fun teaRig(): ChatEngineRig = newRig(
        // The check keeps nothing of what recall found.
        answer = { prompt -> if (RELEVANCE in prompt) """{"keep": []}""" else GatedScriptedProvider.afterTheTurn(prompt) },
    ) { s -> s.copy(assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) }) }.also { rig ->
        val memories = rig.koin.get<MemoryRepository>()
        rig.drive { teaMemories.forEach { memories.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, it) } }
        rig.provider.script(MODEL_ID, reply("Green tea, as usual."))
    }

    @Test
    fun `his own turn searches with the model, checks what it recalled and is read for memories`() {
        val rig = teaRig()
        val id = rig.newChat()

        rig.send(id, "Which tea should I make this morning?")
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 10_000) { it.title == "A short title" }
        rig.awaitMemoryWork(id)

        val turn = rig.provider.requests.single()
        assertEquals(setOf<BuiltInTools>(BuiltInTools.Search), turn.builtInTools)
        assertFalse("the check dropped it", turn.text().contains("iced tea"))
        assertEquals(1, rig.provider.sideRequests.count { RELEVANCE in it.text() })
        assertEquals(1, rig.extractions().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a sealed run goes out without the provider's own tools, its title too, though it is unsealed by then`() {
        val rig = teaRig()
        val id = rig.newChat()
        HeadlessConversations.mark(id)
        HeadlessConversations.markSealed(id)
        marked += id
        // As the worker does: the run's marks go the moment it is over, before the title is asked for.
        val ticket = TurnTicket()
        ticket.finished.invokeOnCompletion { HeadlessConversations.unmark(id) }

        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("Which tea should I make this morning?")), ticket = ticket)
        rig.awaitState(id, timeoutMs = 10_000) { it.title == "A short title" }
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.awaitMemoryWork(id)

        val turn = rig.provider.requests.single()
        assertEquals("the turn", emptySet<BuiltInTools>(), turn.builtInTools)
        assertTrue("what recall found stays: ${turn.text()}", turn.text().contains("iced tea"))
        assertEquals("no check of them on the fast model", 0, rig.provider.sideRequests.count { RELEVANCE in it.text() })
        val title = rig.provider.sideRequests.single()
        assertEquals("the title carries the run's words", emptySet<BuiltInTools>(), title.builtInTools)
        assertTrue(title.text(), title.text().contains("Green tea, as usual."))
        assertFalse("the seal is off", HeadlessConversations.isSealed(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an unattended run is never read for memories, though its mark is off when the job would start`() {
        val rig = teaRig()
        val id = rig.newChat()
        HeadlessConversations.mark(id)
        marked += id
        val ticket = TurnTicket()
        ticket.finished.invokeOnCompletion { HeadlessConversations.unmark(id) }

        rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("Which tea should I make this morning?")), ticket = ticket)
        rig.awaitState(id, timeoutMs = 10_000) { it.title == "A short title" }
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.awaitMemoryWork(id)

        assertFalse("the mark is off", HeadlessConversations.isHeadless(id))
        assertEquals(0, rig.extractions().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a shell command that waits for him is put in plain words, in his own chat only`() {
        val shell = Tool(name = "termux_run_command", description = "test tool", needsApproval = { true }, execute = { listOf(UIMessagePart.Text("ok")) })
        val rig = newRig(
            answer = { prompt -> if (prompt.startsWith(PLAIN_WORDS)) "MATCH: yes\nWHAT: Lists the files." else GatedScriptedProvider.afterTheTurn(prompt) },
            tools = listOf(shell),
        ) { it }
        fun commandWaits(id: Uuid, folder: String) {
            // A call is checked once in the life of the process: each needs an id of its own.
            rig.provider.script(MODEL_ID, toolCall("call-${Uuid.random()}", "termux_run_command", """{"command":"ls $folder"}"""))
            rig.send(id, "list the $folder folder")
            rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
            rig.awaitIdle(id, timeoutMs = 10_000)
        }

        // His Telegram chat with the bot has an approval of its own; an incognito chat leaves nothing behind.
        val telegram = rig.newChat().also { HeadlessConversations.markOwnerChannel(it); marked += it }
        commandWaits(telegram, "music")
        val incognito = rig.newChat()
        rig.service.getOrCreateSession(incognito).acquire()
        rig.service.updateConversationState(incognito) { it.copy(isEphemeral = true) }
        commandWaits(incognito, "letters")
        commandWaits(rig.newChat(), "photos")

        rig.awaitValue { rig.provider.sideRequests.firstOrNull { it.text().startsWith(PLAIN_WORDS) && "ls photos" in it.text() } }
        assertEquals("one check, of the command in his own chat", 1, rig.provider.sideRequests.count { it.text().startsWith(PLAIN_WORDS) })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** Sends one promise with memory off and gives what the ledger holds after it. */
    private fun ledgerAfterAPromise(kept: Boolean): Pair<ChatEngineRig, List<String>> {
        val rig = newRig(
            answer = { prompt ->
                if ("\nExchange:\n" in prompt) """{"commitments":[{"text":"Send Dana the draft","due":null}]}""" else GatedScriptedProvider.afterTheTurn(prompt)
            },
        ) { s -> s.copy(commitmentExtractionEnabled = kept, assistants = s.assistants.map { it.copy(enableMemory = false) }) }
        rig.provider.script(MODEL_ID, reply("Good."))
        val id = rig.newChat()
        rig.send(id, "I will send Dana the draft")
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.awaitMemoryWork(id)
        return rig to rig.drive { rig.db.commitmentDao().activeOnce() }.map { it.text }
    }

    @Test
    fun `with memory off what he promises is still written down`() {
        val (rig, ledger) = ledgerAfterAPromise(kept = true)
        assertEquals(listOf("Send Dana the draft"), ledger)
        assertEquals(1, rig.extractions().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with the ledger off too nothing is read for it`() {
        val (rig, ledger) = ledgerAfterAPromise(kept = false)
        assertEquals(emptyList<String>(), ledger)
        assertEquals(0, rig.extractions().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        /** How the check of recalled memories puts its question. */
        const val RELEVANCE = "Keep only the memories"

        /** How the plain-words look at a waiting shell command opens. */
        const val PLAIN_WORDS = "You review a shell command"
    }
}
