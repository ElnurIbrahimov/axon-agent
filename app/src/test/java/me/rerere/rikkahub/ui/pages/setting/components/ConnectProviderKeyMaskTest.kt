package me.rerere.rikkahub.ui.pages.setting.components

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The connect sheet showed a pasted API key in plain text (and the key field under an address),
 * where the provider settings page masks it. Screen recordings and shoulder-surfing see it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConnectProviderKeyMaskTest {

    @get:Rule
    val compose = createComposeRule()

    private val passwordFields = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)

    private fun show(input: String) {
        compose.setContent {
            MaterialTheme {
                Column {
                    PasteStep(input = input, onInput = {}, key = "sk-SECRET", onKey = {}, onContinue = {}, onManual = {})
                }
            }
        }
    }

    @Test
    fun `a pasted key is masked`() {
        show("sk-ant-api03-SECRETSECRETSECRETSECRET")
        assertEquals(1, compose.onAllNodes(passwordFields).fetchSemanticsNodes().size)
    }

    @Test
    fun `an address shows in the clear and its key field is masked`() {
        show("https://my-gateway.example/v1")
        assertEquals("only the key field", 1, compose.onAllNodes(passwordFields).fetchSemanticsNodes().size)
    }
}
