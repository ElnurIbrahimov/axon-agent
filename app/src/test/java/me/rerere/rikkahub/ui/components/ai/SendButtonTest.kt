package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The round terracotta send button sends once with a confirm tick, and stops a running reply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendButtonTest {

    @get:Rule
    val compose = createComposeRule()

    private class Recorder : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            types += hapticFeedbackType
        }
    }

    private fun render(loading: Boolean, empty: Boolean, recorder: Recorder, onClick: () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recorder) {
                MaterialTheme { SendButton(loading = loading, empty = empty, onClick = onClick, onLongClick = {}) }
            }
        }
    }

    @Test
    fun `send fires once with a confirm haptic`() {
        val recorder = Recorder()
        var sends = 0
        render(loading = false, empty = false, recorder = recorder) { sends++ }

        compose.onNodeWithContentDescription("Send").performClick()

        assertEquals(1, sends)
        assertEquals(listOf(HapticFeedbackType.Confirm), recorder.types)
    }

    @Test
    fun `an empty draft cannot be sent`() {
        val recorder = Recorder()
        var sends = 0
        render(loading = false, empty = true, recorder = recorder) { sends++ }

        compose.onNodeWithContentDescription("Send").performClick()

        assertEquals(0, sends)
        assertEquals(emptyList<HapticFeedbackType>(), recorder.types)
    }

    @Test
    fun `while a reply runs the button stops it`() {
        var stops = 0
        render(loading = true, empty = true, recorder = Recorder()) { stops++ }

        compose.onNodeWithContentDescription("Stop").performClick()

        assertEquals(1, stops)
    }
}
