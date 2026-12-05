package me.rerere.rikkahub.data.ai

import java.io.File
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 6.3 - live plan card wiring: statuses on the annotation (backward compatible),
 * loop stamping, decorated emits, and the status marks in the card.
 */
class PlanLiveWiringTest {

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
    fun `statuses round-trip and legacy rows decode with the default`() {
        val plan = UIMessageAnnotation.Plan(listOf("a", "b"), listOf(PlanStatus.DONE, PlanStatus.RUNNING))
        val encoded = JsonInstant.encodeToString(UIMessageAnnotation.serializer(), plan)
        val decoded = JsonInstant.decodeFromString(UIMessageAnnotation.serializer(), encoded)
        assertEquals(plan, decoded)

        // Legacy shape: the same JSON without the statuses field decodes to the default.
        val legacy = encoded.replace(",\"statuses\":[\"done\",\"running\"]", "")
        assertTrue("strip failed: $legacy", !legacy.contains("statuses"))
        val legacyDecoded = JsonInstant.decodeFromString(UIMessageAnnotation.serializer(), legacy)
        assertEquals(emptyList<String>(), (legacyDecoded as UIMessageAnnotation.Plan).statuses)
    }

    @Test
    fun `generation loop takes the plan from the model's update_plan calls`() {
        val loop = read("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(loop.contains("turnPlan(messages, plannedSteps, room?.replyOwner)"))
        assertTrue(loop.contains("withPlanAnnotation(messages, currentPlanAnnotation())"))
        assertTrue("no made-up progress", !loop.contains("PlanStatus.advance"))
    }

    @Test
    fun `the card renders status marks`() {
        val card = read("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt")
        assertTrue(card.contains("plan?.statuses?.getOrNull(index)"))
        assertTrue(card.contains("\"running\" -> MaterialTheme.colorScheme.primary"))
        val annotation = read("ai/src/main/java/me/rerere/ai/ui/UIMessageAnnotation.kt")
        assertTrue(annotation.contains("val statuses: List<String> = emptyList()"))
    }
}
