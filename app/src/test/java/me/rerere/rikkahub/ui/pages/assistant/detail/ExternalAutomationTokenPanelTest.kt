package me.rerere.rikkahub.ui.pages.assistant.detail

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Tasker/MacroDroid caller token: shown only by its tail, copied whole, created on demand. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExternalAutomationTokenPanelTest {

    @get:Rule
    val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val token = "AbCdEfGhIjKlMnOpQrStUvWxYz012345"

    private val showsToken = SemanticsMatcher("shows the whole token") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(token) }
    }

    @Test
    fun `the token is shown only by its last characters and copied whole`() {
        var copied: String? = null
        compose.setContent { MaterialTheme { ExternalAutomationTokenPanel(token, onCopy = { copied = it }, onRegenerate = {}) } }
        assertEquals(0, compose.onAllNodes(showsToken, useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithText("2345", substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText(context.getString(R.string.external_automation_token_copy)).performClick()
        assertEquals(token, copied)
    }

    @Test
    fun `with no token there is nothing to copy, only a way to create one`() {
        var regenerated = 0
        compose.setContent { MaterialTheme { ExternalAutomationTokenPanel(null, onCopy = {}, onRegenerate = { regenerated++ }) } }
        assertEquals(0, compose.onAllNodesWithText(context.getString(R.string.external_automation_token_copy)).fetchSemanticsNodes().size)
        compose.onNodeWithText(context.getString(R.string.external_automation_token_create)).performClick()
        assertEquals(1, regenerated)
    }
}
