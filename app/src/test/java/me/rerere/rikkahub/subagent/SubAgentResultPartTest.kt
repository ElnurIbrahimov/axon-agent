package me.rerere.rikkahub.subagent

import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.subAgentResultModelText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.6 - background sub-agent completions are a TYPED part: persisted and
 * rendered as a system chip, delivered to the parent model as clearly-labelled external
 * content, never as a synthetic user message.
 */
class SubAgentResultPartTest {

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

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `the typed part serialises and round-trips`() {
        val part = UIMessagePart.SubAgentResult(
            runId = "run-1",
            label = "research",
            status = "SUCCEEDED",
            result = "Found three sources.",
        )
        val encoded = json.encodeToString<UIMessagePart>(part)
        assertTrue("polymorphic discriminator present", encoded.contains("subagent_result"))
        val decoded = json.decodeFromString<UIMessagePart>(encoded)
        assertEquals(part, decoded)
    }

    @Test
    fun `model text labels the content as a delegated run`() {
        val succeeded = subAgentResultModelText(
            UIMessagePart.SubAgentResult("run-1", "research", "SUCCEEDED", result = "Three sources."),
        )
        assertTrue(succeeded.contains("[Sub-agent research — SUCCEEDED]"))
        assertTrue(succeeded.contains("Three sources."))
        assertTrue("model must know it is not user speech", succeeded.contains("not a user message"))

        val failed = subAgentResultModelText(
            UIMessagePart.SubAgentResult("run-2", "crawler", "FAILED", error = "timeout"),
        )
        assertTrue(failed.contains("Error: timeout"))
        assertFalse("no fake result for a failure", failed.contains("\n\n\n"))
    }

    @Test
    fun `the engine sends the typed part and the loop converts it for the model`() {
        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")
        val notify = engine.substringAfter("private suspend fun notifyParentIfBackground(")
            .substringBefore("private suspend fun harvestFinalText(")
        assertTrue(notify.contains("UIMessagePart.SubAgentResult("))
        assertTrue("a run Stop cancelled posts nothing", notify.contains("!shouldNotifyParent(run)"))
        val join = engine.substringAfter("private suspend fun postTeamJoin(").substringBefore("private fun callerIsHeadless(")
        assertTrue("a team Stop cancelled posts no join", join.contains("if (!shouldPostTeamJoin(runs)) return"))
        // A chat he deleted while the helper ran gets nothing, checked after the idle wait.
        listOf(notify, join).forEach { path ->
            val wait = path.indexOf("withTimeoutOrNull(PARENT_IDLE_WAIT_MS)")
            val check = path.indexOf("if (!chatService.takesLateResults(parentUuid))")
            val send = path.indexOf("chatService.sendMessage(parentUuid,")
            assertTrue("a deleted parent is skipped after the wait, before the send: $wait $check $send", wait in 0 until check && check < send)
        }
        assertFalse(
            "the synthetic USER text wake message is gone",
            notify.contains("UIMessagePart.Text(message)"),
        )

        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the wire copy converts the typed part to labelled text",
            loop.contains("UIMessagePart.Text(subAgentResultModelText(part))"),
        )
        assertTrue(loop.contains("internal fun subAgentResultModelText("))

        val chatMessage = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the UI renders a chip for it", chatMessage.contains("is UIMessagePart.SubAgentResult ->"))
        assertTrue(chatMessage.contains("subagent_result_chip_title"))

        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        assertTrue(en.contains("name=\"subagent_result_chip_title\""))
        assertTrue(zh.contains("name=\"subagent_result_chip_title\""))
    }

    // 2026-10-22 ten-lens L01-6 - the child's result reaches the parent as a USER-role part, so
    // the tool-output cap never applied to it.
    @Test
    fun `a huge child result is capped with the in-band marker`() {
        val part = me.rerere.ai.ui.UIMessagePart.SubAgentResult(
            runId = "run-1",
            label = "researcher",
            status = "succeeded",
            result = "x".repeat(200_000),
        )
        val text = me.rerere.rikkahub.data.ai.subAgentResultModelText(part)
        assertTrue("bounded", text.length < 40_000)
        assertTrue("the cut is named", text.contains("truncated"))
        assertTrue("the notice still renders", text.contains("completion notice"))
    }
}
