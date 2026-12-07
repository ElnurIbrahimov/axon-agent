package me.rerere.rikkahub.ui.modifier

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The onClick modifier clicks once by default and ignores taps when it is switched off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ClickableTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(enabled: Boolean?, onClick: () -> Unit) {
        compose.setContent {
            MaterialTheme {
                val clickable = if (enabled == null) {
                    Modifier.onClick(onClick = onClick)
                } else {
                    Modifier.onClick(enabled = enabled, onClick = onClick)
                }
                Box(modifier = Modifier.size(48.dp).testTag("target").then(clickable))
            }
        }
    }

    @Test
    fun `a tap clicks once by default`() {
        var clicks = 0
        render(enabled = null) { clicks++ }

        compose.onNodeWithTag("target").assertIsEnabled().performClick()

        assertEquals(1, clicks)
    }

    @Test
    fun `a switched-off target ignores the tap`() {
        var clicks = 0
        render(enabled = false) { clicks++ }

        compose.onNodeWithTag("target").assertIsNotEnabled().performClick()

        assertEquals(0, clicks)
    }
}
