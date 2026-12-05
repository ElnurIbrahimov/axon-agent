package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A link in a paragraph that also holds an image opens through the safe link handler. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LinkBesideImageTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a relative link beside an image goes to the safe handler`() {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalUriHandler provides handler,
                LocalNavController provides Navigator(mutableListOf()),
                LocalSettings provides Settings(),
            ) {
                MaterialTheme {
                    MarkdownBlock(content = "See [the notes](notes/readme.md) ![pic](https://example.com/a.png)")
                }
            }
        }
        compose.onNodeWithText("the notes").performClick()
        assertEquals(listOf("notes/readme.md"), opened)
    }
}
