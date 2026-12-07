package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Set up Python" is off until the Linux shell is installed, and the page says why. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspacePythonSetupReasonTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(canStart: Boolean, needsShell: Boolean) {
        compose.setContent {
            MaterialTheme {
                WorkspacePythonSetup(
                    setup = PythonSetup.Idle,
                    canStart = canStart,
                    needsShell = needsShell,
                    onSetup = {},
                    onCancel = {},
                )
            }
        }
    }

    @Test
    fun `without the shell the reason shows and the button is off`() {
        render(canStart = false, needsShell = true)

        compose.onNodeWithText("Please install Rootfs first").assertExists()
        compose.onNodeWithText("Set up Python").assertIsNotEnabled()
    }

    @Test
    fun `with the shell there is no reason and the button is on`() {
        render(canStart = true, needsShell = false)

        compose.onNodeWithText("Please install Rootfs first").assertDoesNotExist()
        compose.onNodeWithText("Set up Python").assertIsEnabled()
    }
}
