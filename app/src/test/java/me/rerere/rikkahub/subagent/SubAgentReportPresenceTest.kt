package me.rerere.rikkahub.subagent

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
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
 * Group M re-review 3, N11: a background sub-agent (or team) dispatched from a turn he is not present
 * for (a group's Telegram message, a turn the app started) reports back not present too. Before,
 * the report started a present turn in the same chat, which got My servers, writes and keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubAgentReportPresenceTest {

    private var rig: ChatEngineRig? = null
    private val seenPresence = CopyOnWriteArrayList<Boolean>()
    private var parent: Uuid? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** A classified read (runs unasked) that records whether its turn is marked not present. */
    private val probe = Tool(
        name = "get_time_info",
        description = "test tool",
        needsApproval = { false },
        execute = {
            seenPresence += HeadlessConversations.inAppTurn(parent!!)
            listOf(UIMessagePart.Text("ok"))
        },
    )

    /**
     * Dispatches one background run (or a one-member background team) from [parent], held not
     * present by [marked] only while the dispatch runs; the child finishes after the mark ended, and
     * its report's turn calls the probe.
     */
    private fun reportPresence(marked: Boolean, team: Boolean, boundToTelegramChat: Long? = null): List<Boolean> {
        val rig = ChatEngineRig(listOf(probe)).also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("look into it in the background"), UIMessage.assistant("On it."))).also { parent = it }
        // A room bridged to a Telegram chat: its binding, as TelegramBotService saves it.
        boundToTelegramChat?.let { chatId ->
            rig.drive {
                rig.koin.get<me.rerere.rikkahub.data.repository.TelegramChatRepository>().upsert(
                    me.rerere.rikkahub.data.db.entity.TelegramChatEntity(chatId, id.toString(), createdAtMs = 0L, lastMessageAtMs = 0L),
                )
            }
        }
        // Reply 1 is the child's, held at its gate; then the report's turn calls the probe.
        rig.provider.script(MODEL_ID, reply("found it", pauseAfterChunk = 1), toolCall("call-1", probe.name, "{}"), reply("done"))
        val engine = rig.koin.get<SubAgentEngine>()
        val lead = rig.settings.settingsFlow.value.assistantId.toString()
        val request = SubAgentRequest(task = "look it up", runInBackground = true)

        if (marked) HeadlessConversations.beginAppTurn(id)
        try {
            if (team) {
                val result = rig.drive { engine.dispatchTeam(lead, id.toString(), "team-1", null, listOf(request), waitAny = false) }
                assertTrue(result.toString(), result is SubAgentEngine.TeamResult.Ok)
            } else {
                val result = rig.drive { engine.dispatch(lead, id.toString(), request) }
                assertTrue(result.toString(), result is SubAgentEngine.DispatchResult.Ok)
            }
        } finally {
            if (marked) HeadlessConversations.endAppTurn(id)
        }

        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id, timeoutMs = 15_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains("done") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        return seenPresence.toList()
    }

    @Test
    fun backgroundRunReportFromNotPresentTurnRunsNotPresent() {
        assertEquals("the report's turn is not present", listOf(true), reportPresence(marked = true, team = false))
        assertTrue(rig!!.uncaught.toString(), rig!!.uncaught.isEmpty())
    }

    @Test
    fun backgroundRunReportFromHisTurnStaysPresent() {
        assertEquals(listOf(false), reportPresence(marked = false, team = false))
    }

    @Test
    fun backgroundTeamJoinFromNotPresentTurnRunsNotPresent() {
        assertEquals("the join's turn is not present", listOf(true), reportPresence(marked = true, team = true))
        assertTrue(rig!!.uncaught.toString(), rig!!.uncaught.isEmpty())
    }

    @Test
    fun backgroundTeamJoinFromHisTurnStaysPresent() {
        assertEquals(listOf(false), reportPresence(marked = false, team = true))
    }

    /**
     * Group E fix round 1, m5: the fail-closed half. A chat bound to a Telegram chat that is not his
     * (42; no owner chat is set in the rig) reports back not present even with no mark held, for
     * example after his own in-app dispatch in a room bridged to someone else.
     */
    @Test
    fun backgroundRunReportIntoChatBoundToOthersTelegramChatRunsNotPresent() {
        assertEquals("the report's turn is not present", listOf(true), reportPresence(marked = false, team = false, boundToTelegramChat = 42L))
    }
}
