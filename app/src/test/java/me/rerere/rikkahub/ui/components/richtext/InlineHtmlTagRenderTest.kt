package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** R9.5: the normal renderer draws inline HTML tags itself, without showing their markup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InlineHtmlTagRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(markdown: String) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme { MarkdownBlock(content = markdown) }
            }
        }
    }

    @Test
    fun `tags are drawn as styles, not as markup`() {
        show("E = mc<sup>2</sup> and press <kbd>Ctrl</kbd> now")
        compose.onNodeWithText("E = mc2 and press Ctrl now").assertExists()
    }

    @Test
    fun `a tag still waiting for its partner is left out`() {
        show("Water is H<sub>2")
        compose.onNodeWithText("Water is H2").assertExists()
    }

    @Test
    fun `tags inside bold text are drawn too`() {
        show("**x<sup>2</sup> grows**")
        compose.onNodeWithText("x2 grows").assertExists()
    }

    @Test
    fun `a remote image in an html reply waits for a tap`() {
        show("<img src=\"https://img.example/p.png\" alt=\"Dana sales chart\">")
        val chip = RuntimeEnvironment.getApplication().getString(R.string.image_load_remote, "img.example")
        compose.onNodeWithText(chip).assertExists()
        compose.onNodeWithContentDescription("Dana sales chart").assertDoesNotExist()
    }
}
