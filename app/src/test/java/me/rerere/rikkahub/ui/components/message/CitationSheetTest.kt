package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Research upgrade R3.4 - a tapped citation shows the words the claim rests on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CitationSheetTest {

    @get:Rule
    val compose = createComposeRule()

    private val source = CitationSource(
        title = "Kakapo count",
        url = "https://c.org/p",
        domain = "c.org",
        published = "2023-05-01",
        quotes = listOf("252 birds in 2022"),
        snippet = null,
    )

    @Test
    fun `the quote opens the page at that passage`() {
        val opened = mutableListOf<String>()
        compose.setContent { CitationSheetContent(source = source, onOpen = { opened += it }) }
        compose.onNodeWithText("c.org · 2023-05-01").assertExists()
        compose.onNodeWithText("“252 birds in 2022”").performClick()
        compose.onNodeWithText("Open page").performClick()
        assertEquals(listOf("https://c.org/p#:~:text=252%20birds%20in%202022", "https://c.org/p"), opened)
    }

    @Test
    fun `a source without a quote says so`() {
        compose.setContent { CitationSheetContent(source = source.copy(quotes = emptyList(), snippet = "caption"), onOpen = {}) }
        compose.onNodeWithText("caption").assertExists()
        compose.onNodeWithText("No quote was kept", substring = true).assertExists()
    }
}
