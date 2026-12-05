package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolImageAgeingTest {

    private fun screenshotTool(n: Int) = UIMessagePart.Tool(
        toolCallId = "c$n",
        toolName = "screenshot",
        input = "{}",
        output = listOf(UIMessagePart.Image(url = "file:///shot$n.jpg")),
    )

    private fun List<UIMessage>.imagesLeft() =
        flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>().count { tool -> tool.output.any { it is UIMessagePart.Image } }

    @Test
    fun `a multi-step turn keeps only the newest two screenshots`() {
        // Every step of a turn lives in ONE assistant message; counting messages kept all of them.
        val turn = UIMessage(role = MessageRole.ASSISTANT, parts = (1..6).map(::screenshotTool))

        val aged = listOf(UIMessage.user("tap through settings"), turn).ageOldToolImages()

        assertEquals(2, aged.imagesLeft())
        val kept = aged.last().parts.filterIsInstance<UIMessagePart.Tool>()
            .filter { tool -> tool.output.any { it is UIMessagePart.Image } }
            .map { it.toolCallId }
        assertEquals(listOf("c5", "c6"), kept)
    }

    @Test
    fun `screenshots are elided in blocks so the request's start holds for several steps`() {
        // E3: one more elision per step broke the prompt cache at that point on every step.
        val elided = (1..14).map { steps ->
            val turn = UIMessage(role = MessageRole.ASSISTANT, parts = (1..steps).map(::screenshotTool))
            val aged = listOf(UIMessage.user("go"), turn).ageOldToolImages()
            assertEquals("never more than keep + block - 1 images at $steps steps", true, aged.imagesLeft() in 1..5)
            steps - aged.imagesLeft()
        }
        assertEquals(listOf(0, 0, 0, 0, 0, 4, 4, 4, 4, 8, 8, 8, 8, 12), elided)
    }

    @Test
    fun `the owner's own photos are never elided`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(url = "file:///mine.jpg")))
        val turn = UIMessage(role = MessageRole.ASSISTANT, parts = (1..4).map(::screenshotTool))

        val aged = listOf(user, turn).ageOldToolImages()

        assertEquals(user, aged.first())
    }
}
