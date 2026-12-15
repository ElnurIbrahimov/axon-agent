package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.isDialog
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

/** The long-chat warning is a quiet line above the composer, put away per chat per app session, with a shrink button. */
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
                LongChatBanner(
                    sizeInfo = ConversationSizeInfo(900, 0, true, false, true),
                    onDismiss = { seen += "dismiss" },
                    onShrink = { seen += "shrink" },
                )
            }
        }
        compose.onNodeWithText("Shrink now").performClick()
        compose.onNodeWithText("Later").performClick()
        assertEquals(listOf("shrink", "dismiss", "dismiss"), seen)
    }

    @Test
    fun `the warning is a line above the composer, not a dialog`() {
        // It was a modal that greeted him on opening any long chat after every restart.
        compose.setContent {
            MaterialTheme {
                LongChatBanner(sizeInfo = ConversationSizeInfo(900, 0, true, false, true), onDismiss = {})
            }
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("900", substring = true).assertExists()
    }

    @Test
    fun `the line shows while the chat is long, until it is put away`() {
        val long = ConversationSizeInfo(900, 0, true, false, true)
        val short = ConversationSizeInfo(10, 0, false, false, false)
        assertTrue(longChatBannerShows(long, putAway = false))
        assertFalse(longChatBannerShows(long, putAway = true))
        assertFalse(longChatBannerShows(short, putAway = false))
    }
}
