package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R9.10: the kit field draws its label above the field, as a separate node, so TalkBack read a
 * field reached directly as an unnamed edit box. The label is now the field's own name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppTextFieldTalkBackTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a labelled field is named by its label, read once`() {
        compose.setContent {
            MaterialTheme { AppTextField(value = "", onValueChange = {}, labelText = "Email") }
        }
        compose.onNode(hasSetTextAction() and hasContentDescription("Email")).assertExists()
        compose.onAllNodesWithText("Email").assertCountEquals(0)
    }
}
