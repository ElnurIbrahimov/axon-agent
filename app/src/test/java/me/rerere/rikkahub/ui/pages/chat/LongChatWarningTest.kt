package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** The long-chat warning shows once per chat per app session and offers to shrink the chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LongChatWarningTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a chat warned about once is not warned about again this session`() {
        val chat = Uuid.random()
        assertTrue(LongChatWarnings.shouldShow(chat))
        LongChatWarnings.markShown(chat)
        assertFalse(LongChatWarnings.shouldShow(chat))
        assertTrue(LongChatWarnings.shouldShow(Uuid.random()))
    }

    @Test
    fun `the warning offers to shrink the chat`() {
        val seen = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ConversationSizeWarningDialog(
                    sizeInfo = ConversationSizeInfo(900, 0, true, false, true),
                    onDismiss = { seen += "dismiss" },
                    onShrink = { seen += "shrink" },
                )
            }
        }
        compose.onNodeWithText("Shrink now").performClick()
        assertEquals(listOf("shrink", "dismiss"), seen)
    }
}
