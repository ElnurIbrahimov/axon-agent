package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "Share as image" in a reply's menu: there when the chat can draw the card, for replies only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp")
class ShareAsImageEntryTest {

    @get:Rule
    val compose = createComposeRule()

    private val label get() = RuntimeEnvironment.getApplication().getString(R.string.share_reply_as_image)

    private fun sheet(message: UIMessage, share: ((UIMessage) -> Unit)?) {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalShareReplyImage provides share) {
                    ChatMessageActionsSheet(
                        message = message,
                        model = null,
                        onDelete = {},
                        onEdit = {},
                        onShare = {},
                        onFork = {},
                        onSelectAndCopy = {},
                        onWebViewPreview = {},
                        onDismissRequest = {},
                    )
                }
            }
        }
    }

    @Test
    fun `a reply's menu shares it as an image card`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Your brother lives in Baku.")))
        var shared: UIMessage? = null
        sheet(reply) { shared = it }

        compose.onNodeWithText(label).performScrollTo().performClick()

        assertEquals(reply.id, shared?.id)
    }

    @Test
    fun `no entry for his own messages`() {
        val question = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Where?")))
        sheet(question) {}
        // The sheet is up (its plain Share row is there), without the image row.
        compose.onNodeWithText(shareLabel).assertExists()
        assertEquals(0, compose.onAllNodesWithText(label).fetchSemanticsNodes().size)
    }

    @Test
    fun `no entry where nothing can draw the card`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Hi.")))
        sheet(reply, share = null)
        compose.onNodeWithText(shareLabel).assertExists()
        assertEquals(0, compose.onAllNodesWithText(label).fetchSemanticsNodes().size)
    }

    private val shareLabel get() = RuntimeEnvironment.getApplication().getString(R.string.share)
}
