package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MarkdownExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `each reasoning line stays on its own quoted line`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning = "first thought\nsecond thought"), UIMessagePart.Text("Answer")),
        )
        val md = buildMarkdownExport("Chat", "today", listOf(message), emptyMap()) { null }

        assertTrue(md, md.contains("> first thought\n> second thought\n"))
    }

    @Test
    fun `an export that cannot be written reports a failure`() {
        val notAFolder = tmp.newFile("taken")

        assertTrue(writeExportFile(notAFolder, "chat.md", "x".toByteArray()).isFailure)
        assertTrue(writeExportFile(tmp.root, "chat.md", "x".toByteArray()).isSuccess)
    }
}
