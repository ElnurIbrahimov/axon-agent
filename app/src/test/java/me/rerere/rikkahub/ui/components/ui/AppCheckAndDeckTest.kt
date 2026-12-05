package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** AppCheck is one checkbox for TalkBack; the deck answers through its TalkBack actions too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppCheckAndDeckTest {

    @get:Rule
    val compose = createComposeRule()

    private val isCheckbox = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)

    @Test
    fun `the round check is a checkbox and toggles`() {
        val seen = mutableListOf<Boolean>()
        compose.setContent {
            var done by remember { mutableStateOf(false) }
            MaterialTheme {
                AppCheck(checked = done, onCheckedChange = {
                    seen += it
                    done = it
                })
            }
        }
        compose.onAllNodes(isCheckbox).assertCountEquals(1)
        compose.onNode(isCheckbox).assertIsOff().performClick()
        compose.onNode(isCheckbox).assertIsOn()
        assertEquals(listOf(true), seen)
    }

    @Test
    fun `a state-only check has no touch target`() {
        compose.setContent { MaterialTheme { AppCheck(checked = true, onCheckedChange = null) } }
        compose.onAllNodes(isCheckbox).assertCountEquals(0)
    }

    @Test
    fun `a TalkBack action answers the top card and the next one comes up`() {
        val answers = mutableListOf<Pair<String, DeckSwipe>>()
        compose.setContent {
            var cards by remember { mutableStateOf(listOf("first card", "second card")) }
            MaterialTheme {
                AppCardDeck(
                    cards = cards,
                    key = { it },
                    stamps = { DeckStamps(right = "Yes", left = "No", up = "Later") },
                    onSwipe = { card, swipe ->
                        answers += card to swipe
                        cards = cards - card
                    },
                ) { card -> Text(card) }
            }
        }
        compose.onNodeWithText("first card").assertExists()
        val withActions = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        val labels = compose.onNode(withActions).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertEquals(listOf("Yes", "No", "Later"), labels)
        val no = compose.onNode(withActions).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .first { it.label == "No" }
        compose.runOnIdle { no.action() }
        compose.waitForIdle()
        assertEquals(listOf("first card" to DeckSwipe.Left), answers)
        compose.onNodeWithText("second card").assertExists()
        compose.onNodeWithText("first card").assertDoesNotExist()
    }
}
