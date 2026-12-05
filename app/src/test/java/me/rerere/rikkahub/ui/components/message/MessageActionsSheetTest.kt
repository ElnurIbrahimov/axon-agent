package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The message actions sheet on a small screen with every action present. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp")
class MessageActionsSheetTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `delete stays reachable when every action is shown`() {
        var deleted = false
        compose.setContent {
            MaterialTheme {
                ChatMessageActionsSheet(
                    message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hello"))),
                    model = null,
                    onDelete = { deleted = true },
                    onEdit = {},
                    onShare = {},
                    onFork = {},
                    onSelectAndCopy = {},
                    onToggleFavorite = {},
                    onWebViewPreview = {},
                    onRemember = {},
                    onWhyDoYouKnow = {},
                    onShowTrace = {},
                    onDismissRequest = {},
                )
            }
        }
        val delete = RuntimeEnvironment.getApplication().getString(R.string.delete)

        compose.onNodeWithText(delete).performScrollTo().performClick()

        assertTrue(deleted)
    }
}
