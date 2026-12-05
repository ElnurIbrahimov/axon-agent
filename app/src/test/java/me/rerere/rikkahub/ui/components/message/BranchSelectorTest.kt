package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BranchSelectorTest {

    @get:Rule
    val compose = createComposeRule()

    private val node = MessageNode(messages = listOf(UIMessage.assistant("first"), UIMessage.assistant("second")), selectIndex = 1)

    @Test
    fun `branch arrows do nothing while a reply is streaming`() {
        val picked = mutableListOf<Int>()
        compose.setContent { ChatMessageBranchSelector(node = node, enabled = false, onUpdate = { picked += it.selectIndex }) }

        compose.onNodeWithContentDescription("Previous branch").performClick()

        assertTrue(picked.isEmpty())
    }

    @Test
    fun `branch arrows switch branches otherwise`() {
        val picked = mutableListOf<Int>()
        compose.setContent { ChatMessageBranchSelector(node = node, onUpdate = { picked += it.selectIndex }) }

        compose.onNodeWithContentDescription("Previous branch").performClick()

        assertEquals(listOf(0), picked)
    }
}
