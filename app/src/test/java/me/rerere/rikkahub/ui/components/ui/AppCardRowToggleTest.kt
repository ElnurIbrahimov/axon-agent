package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A switch row is one switch for TalkBack: the row toggles, and there is no second switch stop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppCardRowToggleTest {

    @get:Rule
    val compose = createComposeRule()

    private val isSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @Test
    fun `the row is the one switch and toggles`() {
        compose.setContent {
            var on by remember { mutableStateOf(false) }
            MaterialTheme {
                AppCardRow(title = "Wi-Fi only", checked = on, onCheckedChange = { on = it })
            }
        }
        compose.onAllNodes(isSwitch).assertCountEquals(1)
        compose.onNode(isSwitch).assertIsOff().performClick()
        compose.onNode(isSwitch).assertIsOn()
    }
}
