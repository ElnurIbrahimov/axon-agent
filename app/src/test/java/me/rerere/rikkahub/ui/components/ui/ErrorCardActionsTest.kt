package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatErrorKind
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** The error card says what went wrong in plain words and offers what can be done about it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ErrorCardActionsTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(error: ChatError, actions: ChatErrorActions) {
        compose.setContent {
            CompositionLocalProvider(
                LocalNavController provides Navigator(mutableListOf()),
                LocalChatErrorActions provides actions,
            ) {
                MaterialTheme { ErrorCardsDisplay(errors = listOf(error), onDismissError = {}, onClearAllErrors = {}) }
            }
        }
    }

    @Test
    fun `a refused key reads as a plain sentence, the raw text waits behind Details`() {
        val raw = "Incorrect API key provided: sk-abc****"
        show(
            ChatError(error = HttpException(raw, 401), conversationId = Uuid.random(), kind = ChatErrorKind.AUTH),
            ChatErrorActions(onRetry = {}),
        )
        compose.onNodeWithText("The provider refused the API key", substring = true).assertExists()
        compose.onAllNodesWithText(raw).assertCountEquals(0)
        compose.onNodeWithText("Details").performClick()
        compose.onNodeWithText(raw).assertExists()
    }

    @Test
    fun `retry and switch model call back with the error`() {
        val seen = mutableListOf<String>()
        val error = ChatError(error = HttpException("busy", 503), conversationId = Uuid.random(), kind = ChatErrorKind.SERVER, origin = me.rerere.rikkahub.service.ChatErrorOrigin.REPLY)
        show(error, ChatErrorActions(onRetry = { seen += "retry" }, onSwitchModel = { seen += "switch" }))
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Switch model").performClick()
        assertEquals(listOf("retry", "switch"), seen)
    }

    @Test
    fun `a chat too long offers to shrink and retry`() {
        val seen = mutableListOf<String>()
        val error = ChatError(
            error = IllegalStateException("context length exceeded"),
            conversationId = Uuid.random(),
            kind = ChatErrorKind.CONTEXT_LIMIT,
            origin = me.rerere.rikkahub.service.ChatErrorOrigin.REPLY,
        )
        show(error, ChatErrorActions(onRetry = {}, onShrinkAndRetry = { seen += "shrink" }))
        compose.onNodeWithText("Shrink and retry").performClick()
        assertEquals(listOf("shrink"), seen)
    }

    @Test
    fun `a failed translation or approval offers no retry or model switch`() {
        val error = ChatError(error = HttpException("busy", 503), conversationId = Uuid.random(), kind = ChatErrorKind.SERVER)
        show(error, ChatErrorActions(onRetry = {}, onSwitchModel = {}))
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Switch model").assertDoesNotExist()
    }
}
