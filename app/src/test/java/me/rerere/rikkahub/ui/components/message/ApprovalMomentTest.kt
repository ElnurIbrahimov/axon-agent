package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Settings03
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The approval card is the one card that waits on him: Allow and Deny side by side at one width,
 * the grants as quiet words under them, never a ragged wrap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalMomentTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(holdToAllow: Boolean = false) {
        compose.setContent {
            MaterialTheme {
                ToolApprovalCard(
                    title = "Turn Wi-Fi off?",
                    detail = "Settings · can be undone",
                    allowAlways = true,
                    enabled = true,
                    onAllow = {},
                    onAllowChat = {},
                    onAlways = {},
                    onDeny = {},
                    holdToAllow = holdToAllow,
                    icon = HugeIcons.Settings03,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun node(text: String): SemanticsNode = compose.onNodeWithText(text).fetchSemanticsNode()

    @Test
    fun `allow and deny share one row at one width, the grants sit under them`() {
        show()
        compose.onNodeWithTag("tool_approval_card").assertExists()
        val allow = node("Allow").boundsInRoot
        val deny = node("Deny").boundsInRoot
        assertEquals(allow.top, deny.top, 1f)
        assertEquals(allow.width, deny.width, 1f)
        val chat = node("Allow in this chat").boundsInRoot
        val always = node("Always").boundsInRoot
        assertTrue("grants below the answers: $chat vs $allow", chat.top >= allow.bottom - 1f)
        assertEquals(chat.top, always.top, 1f)
    }

    @Test
    fun `a risky call's hold sits beside deny at the same width`() {
        show(holdToAllow = true)
        val hold = node("Hold to allow").boundsInRoot
        val deny = node("Deny").boundsInRoot
        assertEquals(hold.width, deny.width, 1f)
        assertEquals(hold.center.y, deny.center.y, 2f)
    }
}
