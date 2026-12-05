package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatErrorKind
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** A failed reply ends with a quiet card under it, not a red slab; the floating cards keep theirs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QuietErrorCardTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(error: ChatError, actions: ChatErrorActions = ChatErrorActions()) {
        compose.setContent {
            CompositionLocalProvider(
                LocalNavController provides Navigator(mutableListOf()),
                LocalChatErrorActions provides actions,
            ) {
                MaterialTheme { ErrorCard(error = error, onDismiss = {}) }
            }
        }
        compose.waitForIdle()
    }

    private fun replyError(kind: ChatErrorKind = ChatErrorKind.RATE_LIMIT) = ChatError(
        error = HttpException("slow down", 429),
        conversationId = Uuid.random(),
        kind = kind,
        origin = ChatErrorOrigin.REPLY,
    )

    @Test
    fun `only a reply's failure takes the quiet card`() {
        assertTrue(isQuietErrorCard(replyError()))
        assertFalse(isQuietErrorCard(replyError().copy(origin = ChatErrorOrigin.ACTION)))
        assertFalse(isQuietErrorCard(replyError().copy(origin = ChatErrorOrigin.WARNING)))
    }

    @Test
    fun `a failed reply reads as a quiet card with Retry first`() {
        val seen = mutableListOf<String>()
        show(replyError(), ChatErrorActions(onRetry = { seen += "retry" }, onSwitchModel = { seen += "switch" }))
        compose.onNodeWithTag("error_card_quiet").assertExists()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Switch model").performClick()
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText("slow down").assertExists()
        assertEquals(listOf("retry", "switch"), seen)
    }

    @Test
    fun `a failed action keeps the floating card`() {
        show(replyError().copy(origin = ChatErrorOrigin.ACTION))
        compose.onNodeWithTag("error_card_quiet").assertDoesNotExist()
    }
}
