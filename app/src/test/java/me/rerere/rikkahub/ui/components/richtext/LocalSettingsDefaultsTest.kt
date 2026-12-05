package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The floating assistant renders its answer through MarkdownBlock outside RouteActivity's
 * settings provider. A paragraph reads LocalSettings, and the old throwing default crashed
 * the panel on the first answer; an unprovided read must now fall back to defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalSettingsDefaultsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `markdown renders a paragraph with no settings provider`() {
        compose.setContent {
            MarkdownBlock(content = "Hello **there**, a plain answer.")
        }

        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()

        compose.onNodeWithText("there", substring = true, useUnmergedTree = true).assertExists()
    }
}
