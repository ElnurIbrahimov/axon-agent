package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** U3 - a finished page shows as a card: its title, kind, size and version, and Open / Save / Show code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArtifactBlockCardTest {

    @get:Rule
    val compose = createComposeRule()

    private val page = "<html>\n<head><title>Budget planner</title></head>\n<body>hi</body>\n</html>"

    @Test
    fun `the card names the page and every button does its own thing`() {
        val events = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                ArtifactBlockCard(
                    code = page,
                    language = "html",
                    version = 3,
                    saved = false,
                    onOpen = { events += "open" },
                    onSave = { events += "save" },
                    onShowCode = { events += "code" },
                    thumbnail = {},
                )
            }
        }
        compose.onNodeWithText("Budget planner").assertExists()
        compose.onNodeWithText("HTML · 4 lines · v3").assertExists()
        compose.onNodeWithText("Open").performClick()
        compose.onNodeWithText("Save to gallery").performClick()
        compose.onNodeWithText("Show code").performClick()
        assertEquals(listOf("open", "save", "code"), events)
    }

    @Test
    fun `an untitled picture says what it is, and a saved one cannot be saved twice`() {
        compose.setContent {
            MaterialTheme {
                ArtifactBlockCard(
                    code = "<svg></svg>",
                    language = "svg",
                    version = null,
                    saved = true,
                    onOpen = {},
                    onSave = {},
                    onShowCode = {},
                    thumbnail = {},
                )
            }
        }
        compose.onNodeWithText("SVG picture").assertExists()
        compose.onNodeWithText("SVG · 1 line").assertExists()
        compose.onNodeWithText("Saved").assertIsNotEnabled()
    }
}
