package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sharing a provider put its API key on screen as a QR code the moment the sheet opened, with no
 * word that the key was inside, and the QR's screen-reader label carried the whole encoded string.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderShareKeyTest {

    @get:Rule
    val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val provider = ProviderSetting.OpenAI(name = "Mine", apiKey = "sk-SECRETSECRETSECRETSECRET")
    private val encoded = provider.encodeForShare().removePrefix("ai-provider:v1:")

    private val mentionsShareString = SemanticsMatcher("mentions the encoded provider") { node ->
        val said = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        said.any { it.contains(encoded) }
    }

    private fun show() {
        compose.setContent { MaterialTheme { ProviderShareContent(provider) } }
    }

    @Test
    fun `the sheet warns that the key is included`() {
        show()
        assertEquals(1, compose.onAllNodesWithText(context.getString(R.string.share_sheet_key_warning)).fetchSemanticsNodes().size)
    }

    @Test
    fun `the QR code stays hidden until the owner asks for it`() {
        show()
        val qr = context.getString(R.string.share_sheet_qr_description)
        assertEquals(0, compose.onAllNodesWithContentDescription(qr).fetchSemanticsNodes().size)
        compose.onNodeWithText(context.getString(R.string.share_sheet_show_qr)).performClick()
        assertEquals(1, compose.onAllNodesWithContentDescription(qr).fetchSemanticsNodes().size)
    }

    @Test
    fun `the encoded key is never read out to accessibility services`() {
        show()
        compose.onAllNodesWithText(context.getString(R.string.share_sheet_show_qr)).fetchSemanticsNodes()
            .takeIf { it.isNotEmpty() }
            ?.let { compose.onNodeWithText(context.getString(R.string.share_sheet_show_qr)).performClick() }
        assertEquals(0, compose.onAllNodes(mentionsShareString, useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
