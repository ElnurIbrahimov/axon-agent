package me.rerere.rikkahub.ui.pages.today

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase H: Today, the Timeline and the Runs are one Activity page with three tabs; each old route
 * opens it on its tab, and a tab keeps its state while another is shown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayHubPageTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(initial: HubTab) {
        compose.setContent {
            var tab by remember { mutableStateOf(initial) }
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Today))) {
                MaterialTheme {
                    TodayHubScreen(
                        tab = tab,
                        onTabChange = { tab = it },
                        actions = {},
                        today = {
                            Column {
                                Text("today body")
                                // The Running row's "All" switches tabs in place.
                                Text("all running", modifier = Modifier.clickable { tab = HubTab.Runs })
                            }
                        },
                        timeline = {
                            var taps by rememberSaveable { mutableIntStateOf(0) }
                            Text("timeline taps $taps", modifier = Modifier.clickable { taps++ })
                        },
                        runs = { Text("runs body") },
                    )
                }
            }
        }
    }

    /** The tab, not the page title of the same name. */
    private fun tab(label: String) = compose.onAllNodesWithText(label).filterToOne(hasClickAction())

    @Test
    fun `each tab opens on its own body`() {
        render(HubTab.Runs)
        compose.onNodeWithText("runs body").assertExists()
        tab("Timeline").performClick()
        compose.onNodeWithText("timeline taps 0").assertExists()
        tab("Today").performClick()
        compose.onNodeWithText("today body").assertExists()
    }

    @Test
    fun `a link on Today switches tabs in place`() {
        render(HubTab.Today)
        compose.onNodeWithText("all running").performClick()
        compose.onNodeWithText("runs body").assertExists()
    }

    @Test
    fun `a tab keeps its state while another one is shown`() {
        render(HubTab.Timeline)
        compose.onNodeWithText("timeline taps 0").performClick()
        compose.onNodeWithText("timeline taps 1").assertExists()
        tab("Runs").performClick()
        tab("Timeline").performClick()
        compose.onNodeWithText("timeline taps 1").assertExists()
    }
}
