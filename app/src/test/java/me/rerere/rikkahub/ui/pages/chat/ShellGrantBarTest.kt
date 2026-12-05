package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** While Termux may run without asking, the chat says so and offers Revoke. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShellGrantBarTest {

    @get:Rule
    val compose = createComposeRule()

    private val chat = Uuid.random()

    @After
    fun tearDown() = ToolApprovalAllowList.clearChat(chat)

    @Test
    fun `a live task grant shows, and Revoke ends it`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        compose.setContent { MaterialTheme { ShellGrantBar(chat) } }

        compose.onNodeWithText("Termux runs without asking until this task ends").assertExists()
        compose.onNodeWithText("Revoke").performClick()

        assertFalse(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
        compose.onNodeWithText("Revoke").assertDoesNotExist()
    }

    @Test
    fun `no grant, no bar`() {
        compose.setContent { MaterialTheme { ShellGrantBar(chat) } }
        compose.onNodeWithText("Revoke").assertDoesNotExist()
    }
}
