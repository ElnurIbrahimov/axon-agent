package me.rerere.rikkahub.ui.hooks

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Content composed but off screen (the closed side panel) holds its motion as with reduced
 * motion: rings, dots and sculptures run no frame loop there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MotionHeldTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `off screen, motion holds still`() {
        compose.setContent {
            CompositionLocalProvider(LocalMotionHeld provides true) {
                Text(if (rememberReducedMotion()) "still" else "moving")
            }
        }
        compose.onNodeWithText("still").assertExists()
    }

    @Test
    fun `on screen, motion follows the system setting`() {
        compose.setContent {
            CompositionLocalProvider(LocalMotionHeld provides false) {
                Text(if (rememberReducedMotion()) "still" else "moving")
            }
        }
        compose.onNodeWithText("moving").assertExists()
    }
}
