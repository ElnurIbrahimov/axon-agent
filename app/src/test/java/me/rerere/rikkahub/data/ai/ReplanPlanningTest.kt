package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 6.3 (re-plan) - a reflection retry's planning call carries the failure
 * context so the revised plan can route around it.
 */
class ReplanPlanningTest {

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

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `replan text is the original when there is no note`() {
        assertEquals("do the thing", PlanningPass.replanUserText("do the thing", null))
        assertEquals("do the thing", PlanningPass.replanUserText("do the thing", "  "))
    }

    @Test
    fun `replan text embeds a bounded failure note`() {
        val longNote = "x".repeat(1000)
        val out = PlanningPass.replanUserText("do the thing", longNote)
        assertTrue(out.startsWith("do the thing"))
        assertTrue(out.contains("Previous attempt stopped early"))
        // note capped at 300 chars before embedding
        assertTrue(out.length < 2000)
    }

    @Test
    fun `the loop and service are wired for replanning`() {
        val loop = read("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(loop.contains("replanNote: String? = null,"))
        assertTrue(loop.contains("PlanningPass.replanUserText(planningText, replanNote)"))
        assertTrue("dig 02 F1 - planning input goes through the shared resolver",
            loop.contains("PlanningPass.planningInput("))
        val service = read("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt")
        assertTrue(service.contains("replanNote = reflectionNote,"))
    }

    @Test
    fun `planning input prefers the fresh user tail`() {
        assertEquals(
            "new question",
            PlanningPass.planningInput(
                lastRealIsUser = true,
                lastRealText = "  new question  ",
                lastUserText = "new question",
                replanNote = null,
            ),
        )
    }

    @Test
    fun `a replan retry plans from the last user message over an assistant tail`() {
        // dig 02 F1 - the exact regression: freshTurnText was null here, so the planning
        // pass (with its replan note) never ran on reflection retries.
        assertEquals(
            "original question",
            PlanningPass.planningInput(
                lastRealIsUser = false,
                lastRealText = "failed answer",
                lastUserText = "original question",
                replanNote = "stopped early",
            ),
        )
    }

    @Test
    fun `an assistant tail without a note never plans`() {
        assertEquals(
            null,
            PlanningPass.planningInput(
                lastRealIsUser = false,
                lastRealText = "assistant text",
                lastUserText = "user text",
                replanNote = null,
            ),
        )
    }
}
