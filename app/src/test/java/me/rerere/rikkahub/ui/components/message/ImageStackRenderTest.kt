package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Five images are one fanned stack with "5 images" under it; one image is one card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImageStackRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private fun images(n: Int) = (1..n).map { UIMessagePart.Image(url = "file:///images/$it.png") }

    private fun cards() = compose.onAllNodesWithTag(IMAGE_CARD_TAG, useUnmergedTree = true).fetchSemanticsNodes()

    @Test
    fun `five images are one stack of four cards with a count under it`() {
        compose.setContent { MaterialTheme { ImageStack(images = images(5), role = MessageRole.USER) } }

        assertEquals(1, compose.onAllNodesWithTag(IMAGE_STACK_TAG).fetchSemanticsNodes().size)
        assertEquals("the top card and three behind it", 4, cards().size)
        compose.onNodeWithText("5 images").assertExists()
    }

    @Test
    fun `the whole fan is one tap target that says what it is`() {
        compose.setContent { MaterialTheme { ImageStack(images = images(5), role = MessageRole.USER) } }

        val stack = compose.onNodeWithTag(IMAGE_STACK_TAG)
        stack.assertHasClickAction()
        compose.onNodeWithContentDescription("5 images").assertExists()
        // The cards behind reach past the top card; a tap there opens the images, not the message.
        val stackWidth = stack.fetchSemanticsNode().size.width
        assertTrue("the tap target covers the fan", stackWidth > cards().maxOf { it.size.width })
    }

    @Test
    fun `one image is one card with no count`() {
        compose.setContent { MaterialTheme { ImageStack(images = images(1), role = MessageRole.ASSISTANT) } }

        assertEquals(1, compose.onAllNodesWithTag(IMAGE_STACK_TAG).fetchSemanticsNodes().size)
        assertEquals(1, cards().size)
        assertEquals(0, compose.onAllNodesWithText("image", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithContentDescription("1 image").assertExists()
    }

    @Test
    fun `images still arriving keep their placeholders in the stack`() {
        val arriving = listOf(UIMessagePart.Image(url = ""), UIMessagePart.Image(url = "data:image/png;base64,"))
        compose.setContent { MaterialTheme { ImageStack(images = arriving, role = MessageRole.ASSISTANT) } }

        assertEquals(2, cards().size)
        compose.onNodeWithText("2 images").assertExists()
    }
}
