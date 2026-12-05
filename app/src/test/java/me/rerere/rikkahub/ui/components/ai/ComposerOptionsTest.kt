package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.room.RoomModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The composer is one row now: model, web search and thinking sit behind "+" (the header and the
 * thinking chip open the same pickers); in a room the model and thinking rows apply to everyone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComposerOptionsTest {

    @get:Rule
    val compose = createComposeRule()

    private fun settings(reasoning: Boolean, level: ReasoningLevel = ReasoningLevel.AUTO): Settings {
        val model = Model(
            modelId = "deepseek-flash",
            displayName = "deepseek-flash",
            abilities = if (reasoning) listOf(ModelAbility.REASONING) else emptyList(),
        )
        val dummy = Settings.dummy()
        return dummy.copy(
            chatModelId = model.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
            assistants = dummy.assistants.map { it.copy(chatModelId = null, reasoningLevel = level) },
        )
    }

    @Test
    fun `the plus sheet lists the model, web search and thinking, each opening its picker`() {
        val opened = mutableListOf<ComposerPicker>()
        compose.setContent {
            MaterialTheme {
                ComposerOptions(settings = settings(reasoning = true), enableSearch = false, researchDepth = null, onOpen = { opened += it })
            }
        }

        compose.onNodeWithText("Model").assertExists()
        compose.onNodeWithText("DeepSeek Flash").performClick()
        compose.onNodeWithText("Web search").performClick()
        compose.onNodeWithText("Thinking").performClick()
        compose.onNodeWithText("Auto").assertExists()

        assertEquals(listOf(ComposerPicker.Model, ComposerPicker.Search, ComposerPicker.Reasoning), opened)
    }

    @Test
    fun `a model that cannot think has no thinking row, and no model asks for one`() {
        val noModel = settings(reasoning = false).let { it.copy(chatModelId = kotlin.uuid.Uuid.random()) }
        compose.setContent {
            MaterialTheme {
                ComposerOptions(settings = noModel, enableSearch = true, researchDepth = null, onOpen = {})
            }
        }

        compose.onNodeWithText("Choose a model").assertExists()
        compose.onNodeWithText("Web search").assertExists()
        compose.onNodeWithText("Thinking").assertDoesNotExist()
    }

    @Test
    fun `in a room the rows show the room's picks - Mixed and each agent's own`() {
        val opened = mutableListOf<ComposerPicker>()
        compose.setContent {
            MaterialTheme {
                ComposerOptions(
                    // The current assistant's model cannot think; a member's can.
                    settings = settings(reasoning = false),
                    enableSearch = false,
                    researchDepth = null,
                    onOpen = { opened += it },
                    room = RoomModels.Summary(model = RoomModels.Pick.Mixed, canReason = true, reasoning = null),
                )
            }
        }

        compose.onNodeWithText("Mixed").performClick()
        compose.onNodeWithText("Each agent's own").performClick()
        compose.onNodeWithText("DeepSeek Flash").assertDoesNotExist()

        assertEquals(listOf(ComposerPicker.Model, ComposerPicker.Reasoning), opened)
    }

    @Test
    fun `in a room on one model and one level the rows name them, and no thinker hides thinking`() {
        val model = Model(modelId = "deepseek-pro", displayName = "deepseek-pro")
        var room by mutableStateOf(RoomModels.Summary(model = RoomModels.Pick.One(model), canReason = true, reasoning = ReasoningLevel.HIGH))
        compose.setContent {
            MaterialTheme {
                ComposerOptions(settings = settings(reasoning = true), enableSearch = false, researchDepth = null, onOpen = {}, room = room)
            }
        }

        compose.onNodeWithText("DeepSeek Pro").assertExists()
        compose.onNodeWithText("High").assertExists()

        room = RoomModels.Summary(model = RoomModels.Pick.None, canReason = false, reasoning = null)
        compose.onNodeWithText("Choose a model").assertExists()
        compose.onNodeWithText("Thinking").assertDoesNotExist()
    }

    @Test
    fun `the composer chip names the thinking level and opens its picker`() {
        var taps = 0
        compose.setContent { MaterialTheme { ComposerReasoningChip(level = "XHigh", onClick = { taps++ }) } }

        compose.onNodeWithText("XHigh").performClick()

        assertEquals(1, taps)
    }

    @Test
    fun `the plus button names itself and takes a tap`() {
        var taps = 0
        compose.setContent { MaterialTheme { ComposerPlusButton(onClick = { taps++ }) } }

        compose.onNodeWithContentDescription("More options").performClick()

        assertEquals(1, taps)
    }

    @Test
    fun `the full-screen editor is offered once a draft is long`() {
        assertFalse(isLongDraft("Plan my week"))
        assertTrue(isLongDraft("one\ntwo\nthree"))
        assertTrue(isLongDraft("x".repeat(120)))
    }
}
