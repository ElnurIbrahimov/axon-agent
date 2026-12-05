package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A research reply can carry 50 sources; every one of them must be reachable in the sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SourcesSheetScrollTest {

    @get:Rule
    val compose = createComposeRule()

    private val sources = (1..50).map {
        ToolCitationSource(id = "id$it", title = "Source number $it", url = "https://site$it.example/p", host = "site$it.example")
    }

    @Test
    fun `the last of fifty sources can be scrolled to and opened`() {
        val opened = mutableListOf<String>()
        compose.setContent {
            Box(Modifier.height(400.dp)) {
                ToolCitationSourceList(sources = sources, onOpenSource = { opened += it })
            }
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Source number 50"))
        compose.onNodeWithText("Source number 50").performClick()
        assertEquals(listOf("id50"), opened)
    }
}
