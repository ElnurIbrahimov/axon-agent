package me.rerere.rikkahub.ui.pages.personal

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.launch
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Me: Commitments, Journal, Ideas, People, Knows you and Memory review are six tabs of one page;
 * each old route opens it on its tab, a tab keeps its state while another is shown, the links
 * between them switch tabs in place, and an undo started on one tab outlives a tab switch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MePageTest {

    @get:Rule
    val compose = createComposeRule()

    private val labels = mapOf(
        MeTab.Commitments to "Commitments",
        MeTab.Journal to "Journal",
        MeTab.Ideas to "Ideas",
        MeTab.People to "People",
        MeTab.KnowsYou to "Knows you",
        MeTab.MemoryReview to "Memory review",
    )

    private val backStack = mutableListOf<NavKey>(Screen.Me())

    /** What the test's Memory review body heard back from its snackbar. */
    private var undone = false

    /** The tab the page shows; a test sets it the way a route's initialTab would. */
    private var shown by mutableStateOf(MeTab.Commitments)

    private fun render(initial: MeTab) {
        shown = initial
        compose.setContent {
            val host = remember { SnackbarHostState() }
            CompositionLocalProvider(LocalNavController provides Navigator(backStack)) {
                MaterialTheme {
                    MeScreen(
                        tab = shown,
                        onTabChange = { shown = it },
                        snackbarHostState = host,
                        actions = {},
                        floatingActionButton = {},
                        body = { which, _, scope ->
                            when (which) {
                                MeTab.Commitments -> Text("call Dana back")
                                MeTab.Journal -> {
                                    var taps by rememberSaveable { mutableIntStateOf(0) }
                                    Text("journal taps $taps", modifier = Modifier.clickable { taps++ })
                                }
                                // An idea that came from the journal opens the Journal tab in place.
                                MeTab.Ideas -> Text("idea from the journal", modifier = Modifier.clickable { shown = MeTab.Journal })
                                MeTab.People -> Text("Sam, 4 memories")
                                MeTab.KnowsYou -> Text("score ring")
                                MeTab.MemoryReview -> Column {
                                    Text("Sam may be two people", modifier = Modifier.clickable { shown = MeTab.People })
                                    Text("still open: call Dana", modifier = Modifier.clickable { shown = MeTab.Commitments })
                                    Text(
                                        "forget Sam's dentist",
                                        modifier = Modifier.clickable {
                                            scope.launch {
                                                val result = host.showSnackbar("Forgotten", "Undo", duration = SnackbarDuration.Indefinite)
                                                if (result == SnackbarResult.ActionPerformed) undone = true
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    /** The tab, not a body line that shares its words. Six tabs scroll, so tap by its action. */
    private fun tab(tab: MeTab) = compose.onAllNodesWithText(labels.getValue(tab)).filterToOne(hasClickAction())

    private fun open(tab: MeTab) {
        tab(tab).performSemanticsAction(SemanticsActions.OnClick)
    }

    private val bodies = mapOf(
        MeTab.Commitments to "call Dana back",
        MeTab.Journal to "journal taps 0",
        MeTab.Ideas to "idea from the journal",
        MeTab.People to "Sam, 4 memories",
        MeTab.KnowsYou to "score ring",
        MeTab.MemoryReview to "Sam may be two people",
    )

    @Test
    fun `each old route opens the page on its own tab`() {
        render(MeTab.Commitments)
        // The large title can sit in both rows of the app bar, so take the first match.
        compose.onAllNodesWithText("Me").onFirst().assertExists()
        MeTab.entries.forEach { route ->
            compose.runOnIdle { shown = route }
            tab(route).assertIsSelected()
            compose.onNodeWithText(bodies.getValue(route)).assertExists()
            (MeTab.entries - route).forEach { other ->
                tab(other).assertIsNotSelected()
                compose.onNodeWithText(bodies.getValue(other)).assertDoesNotExist()
            }
        }
    }

    @Test
    fun `the sidebar's Me row opens on Commitments`() {
        assertEquals(MeTab.Commitments, Screen.Me().tab)
    }

    @Test
    fun `tapping a tab shows its body`() {
        render(MeTab.Commitments)
        open(MeTab.KnowsYou)
        compose.onNodeWithText("score ring").assertExists()
        tab(MeTab.KnowsYou).assertIsSelected()
        open(MeTab.People)
        compose.onNodeWithText("Sam, 4 memories").assertExists()
        assertEquals(listOf<NavKey>(Screen.Me()), backStack)
    }

    @Test
    fun `a tab keeps its state while another one is shown`() {
        render(MeTab.Journal)
        compose.onNodeWithText("journal taps 0").performClick()
        compose.onNodeWithText("journal taps 1").assertExists()
        open(MeTab.Ideas)
        open(MeTab.Journal)
        compose.onNodeWithText("journal taps 1").assertExists()
    }

    @Test
    fun `the links between tabs switch in place, with nothing pushed`() {
        render(MeTab.Ideas)
        compose.onNodeWithText("idea from the journal").performClick()
        tab(MeTab.Journal).assertIsSelected()

        open(MeTab.MemoryReview)
        compose.onNodeWithText("Sam may be two people").performClick()
        tab(MeTab.People).assertIsSelected()

        open(MeTab.MemoryReview)
        compose.onNodeWithText("still open: call Dana").performClick()
        tab(MeTab.Commitments).assertIsSelected()
        compose.onNodeWithText("call Dana back").assertExists()

        assertEquals(listOf<NavKey>(Screen.Me()), backStack)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `an undo started on memory review outlives a tab switch`() {
        render(MeTab.MemoryReview)
        compose.onNodeWithText("forget Sam's dentist").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Undo"), timeoutMillis = 5_000)

        open(MeTab.Journal)
        compose.onNodeWithText("journal taps 0").assertExists()
        compose.onNodeWithText("Undo").assertExists().performClick()

        compose.waitForIdle()
        assertTrue("the undo reached the tab's flow after the switch", undone)
    }
}
