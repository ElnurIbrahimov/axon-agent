package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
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

/** The search mode sheet the composer's "+" sheet and its search chip open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SearchPickerSheetTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `picking research from the sheet asks for the research mode`() {
        val settings = Settings.dummy()
        val picked = mutableListOf<SearchMode>()
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf()),
            ) {
                SearchPickerSheet(
                    enableSearch = true,
                    settings = settings,
                    researchDepth = null,
                    onUpdateSearchMode = { picked += it },
                    onUpdateSearchService = {},
                    model = null,
                    onDismissRequest = {},
                )
            }
        }
        compose.onNodeWithText("Research").performClick()
        assertEquals(listOf(SearchMode.RESEARCH), picked)
        assertEquals("research", SearchMode.RESEARCH.researchDepth())
        assertEquals("deep", SearchMode.DEEP.researchDepth())
        assertEquals(null, SearchMode.LOCAL.researchDepth())
    }
}
