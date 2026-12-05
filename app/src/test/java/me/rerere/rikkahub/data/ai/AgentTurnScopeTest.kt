package me.rerere.rikkahub.data.ai

import java.io.File
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.4 - per-turn navigation tracking. A headless turn (cron / Telegram /
 * sub-agent) used to reset the process-global tracker, potentially corrupting an overlapping
 * interactive turn's auto-return decision and even driving the app to the front itself.
 */
class AgentTurnScopeTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `turns are isolated by conversation and slots do not leak`() {
        AgentTurnTracker.clearForTest()
        val interactive = Uuid.random()
        val headless = Uuid.random()

        AgentTurnTracker.beginTurn(interactive)
        AgentTurnTracker.beginTurn(headless)
        AgentTurnTracker.recordNavigatedAway(interactive, "com.example.chrome")
        AgentTurnTracker.recordAutomationAction(interactive)

        assertTrue(AgentTurnTracker.didNavigateAway(interactive))
        assertEquals("com.example.chrome", AgentTurnTracker.lastDestination(interactive))
        assertTrue(AgentTurnTracker.didAutomate(interactive))

        // The headless sibling sees none of it and finishing it changes nothing.
        assertFalse(AgentTurnTracker.didNavigateAway(headless))
        assertNull(AgentTurnTracker.lastDestination(headless))
        assertFalse(AgentTurnTracker.didAutomate(headless))
        AgentTurnTracker.endTurn(headless)
        assertTrue("ending a headless turn leaves the interactive record intact", AgentTurnTracker.didNavigateAway(interactive))
        assertEquals(1, AgentTurnTracker.activeTurnCount())

        AgentTurnTracker.endTurn(interactive)
        assertEquals("no per-turn slots leak after completion", 0, AgentTurnTracker.activeTurnCount())
        assertFalse("after completion the slot cannot be read", AgentTurnTracker.didNavigateAway(interactive))
    }

    @Test
    fun `ending a turn after a new one began cannot erase the new turn`() {
        AgentTurnTracker.clearForTest()
        val conversationId = Uuid.random()
        AgentTurnTracker.beginTurn(conversationId)
        AgentTurnTracker.beginTurn(conversationId) // back-to-back turns on the same chat
        AgentTurnTracker.recordAutomationAction(conversationId)
        AgentTurnTracker.endTurn(conversationId)
        AgentTurnTracker.endTurn(conversationId)
        assertEquals(0, AgentTurnTracker.activeTurnCount())
    }

    @Test
    fun `tools without a conversation id still inform the interactive turn`() {
        AgentTurnTracker.clearForTest()
        val conversationId = Uuid.random()
        AgentTurnTracker.beginTurn(conversationId)
        // Legacy call site: no conversation id resolvable, records into the unattributed slot.
        AgentTurnTracker.recordAutomationAction(null)
        AgentTurnTracker.recordNavigatedAway(null, "com.example.termux")
        assertTrue("the interactive auto-return still sees legacy tool actions", AgentTurnTracker.didAutomate(conversationId))
        assertTrue(AgentTurnTracker.didNavigateAway(conversationId))
        AgentTurnTracker.clearForTest()
    }

    @Test
    fun `the generation loop scopes begin end and the auto-return to the turn`() {
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        val startBlock = loop.substringAfter(".onStart {").substringBefore(".onCompletion {")
        assertTrue("the turn begins its own slot", startBlock.contains("AgentTurnTracker.beginTurn(conversationId)"))
        val completionBlock = loop.substringAfter(".onCompletion {").substringBefore(".flowOn(")
        assertTrue("auto-return reads this turn's record", completionBlock.contains("handleAutoReturnAfterTurn(conversationId)"))
        assertTrue("the slot is always released", completionBlock.contains("AgentTurnTracker.endTurn(conversationId)"))

        val autoReturn = loop.substringAfter("private fun handleAutoReturnAfterTurn(")
            .substringBefore("val userSwitchedAway")
        assertTrue("headless turns never pull the app to the front", autoReturn.contains("HeadlessConversations.isHeadless(conversationId)"))
        assertTrue("only this turn's navigation is read", autoReturn.contains("didNavigateAway(conversationId)"))
        assertTrue(autoReturn.contains("didAutomate(conversationId)"))
        assertTrue(autoReturn.contains("lastDestination(conversationId)"))
        assertFalse("no process-global tracker reset remains in the loop", loop.contains("AgentTurnTracker.reset()"))
    }

    @Test
    fun `automation tools attribute actions to their conversation`() {
        listOf(
            "AppLauncherTool.kt",
            "FindNodeTool.kt",
            "GlobalActionTool.kt",
            "ScrollTool.kt",
            "SwipeTool.kt",
            "TapTool.kt",
        ).forEach { file ->
            val source = repoFile(
                "app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/$file",
            ).readText().replace("\r\n", "\n")
            assertTrue(
                "$file must import the extension",
                source.contains("import me.rerere.rikkahub.data.ai.conversationUuid"),
            )
            assertFalse(
                "$file still records without a conversation id",
                source.contains("AgentTurnTracker.recordAutomationAction()"),
            )
        }
    }

    @Test
    fun `the overlay ignores a finishing turn while another is still active`() {
        val overlay = repoFile("app/src/main/java/me/rerere/rikkahub/service/AgentOverlay.kt").readText().replace("\r\n", "\n")
        assertTrue("overlay counts active turns", overlay.contains("private var activeTurns = 0"))
        assertTrue("show increments", overlay.contains("activeTurns += 1"))
        assertTrue("hide decrements", overlay.contains("activeTurns = (activeTurns - 1).coerceAtLeast(0)"))
        assertTrue(
            "hide only removes the view at zero, and not while an approval waits",
            overlay.contains("if (activeTurns == 0 && !waitingOnOwner) hideInternal(app)"),
        )
    }
}
