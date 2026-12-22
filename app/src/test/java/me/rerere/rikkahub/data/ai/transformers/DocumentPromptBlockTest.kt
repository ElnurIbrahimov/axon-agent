package me.rerere.rikkahub.data.ai.transformers

import android.app.Application
import android.content.Context
import java.io.File
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** An attached document reaches the model unchanged, and the same on every later turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocumentPromptBlockTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun ctx() = TransformerContext(context, Model(), Assistant(), Settings())

    @Test
    fun `a table row with an empty first cell keeps its first bar`() = runBlocking {
        val table = "| Month | Dana | Sam |\n| --- | --- | --- |\n|  | 5 | 7 |\n  | indented |"
        val file = File(File(context.filesDir, "upload").apply { mkdirs() }, "hours.md").apply { writeText(table) }
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(url = file.toURI().toString(), fileName = "hours.md", mime = "text/markdown"),
                UIMessagePart.Text("Who worked more?"),
            ),
        )

        val first = DocumentAsPromptTransformer.transform(ctx(), listOf(message)).single().parts
        val block = (first.first() as UIMessagePart.Text).text

        assertTrue(block, block.contains("\n$table\n"))
        assertTrue(block, block.startsWith("<UploadFile name=\"hours.md\" path=\"/upload/hours.md\">"))
        assertEquals("the message itself is not touched", message.parts, first.drop(1))
        assertEquals("the same on the next turn", first, DocumentAsPromptTransformer.transform(ctx(), listOf(message)).single().parts)
    }
}
