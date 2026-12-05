package me.rerere.rikkahub.ui

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Compose UI tests run on the JVM: a composable renders, takes a click and recomposes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComposeRobolectricSmokeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a composable renders and recomposes on click`() {
        compose.setContent {
            var taps by remember { mutableIntStateOf(0) }
            Text("taps: $taps", modifier = Modifier.clickable { taps++ })
        }

        compose.onNodeWithText("taps: 0").performClick()

        compose.onNodeWithText("taps: 1").assertExists()
    }
}
