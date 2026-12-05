package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** C3 on screen: the aside's line in its room, the aside's title, and the member choice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomAsideLineRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val axon = RoomPeer(Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"), "Axon", Avatar.Dummy, AgentColors.ink(Kiln.OCHRE, dark = false))
    private val rex = RoomPeer(Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"), "Rex", Avatar.Dummy, AgentColors.ink(Kiln.PLUM, dark = false))
    private val vera = RoomPeer(Uuid.parse("cccccccc-0000-0000-0000-000000000003"), "Vera", Avatar.Dummy, AgentColors.ink(Kiln.SAGE, dark = false))
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex, vera))

    @Test
    fun `the line reads as one quiet line, and open opens the aside`() {
        var opened = 0
        compose.setContent {
            RoomAsideLine(together = "Rex, Vera", result = "settled on the Baku venue", onOpen = { opened++ })
        }
        compose.onNodeWithText("Aside · Rex, Vera: settled on the Baku venue · open")
            .assertHasClickAction()
            .performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `without a way to open it the line only reports`() {
        compose.setContent {
            RoomAsideLine(together = "Rex", result = "Baku", onOpen = null)
        }
        compose.onNodeWithText("Aside · Rex: Baku").assertHasNoClickAction()
    }

    @Test
    fun `the aside's title names its members and its room`() {
        var options = 0
        compose.setContent {
            RoomAsideTitle(together = "Rex, Vera", from = "Trip planning", onClick = { options++ })
        }
        compose.onNodeWithText("from Trip planning", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Aside · Rex, Vera", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Aside · Rex, Vera", substring = true).performClick()
        assertEquals(1, options)
    }

    @Test
    fun `an aside of one says who to ask before anything is said`() {
        compose.setContent {
            RoomAsideEmpty(together = "Rex")
        }
        compose.onNodeWithText("Ask Rex about this").assertExists()
    }

    @Test
    fun `the speaker starts picked, a second joins, a third waits`() {
        var started: List<Uuid>? = null
        compose.setContent {
            RoomAsidePicker(roster = roster, speaker = rex.id, onStart = { started = it }, onDismiss = {})
        }
        compose.onNodeWithText("Vera").performClick()
        compose.onNodeWithText("Axon").performClick()
        compose.onNodeWithText("Start").performClick()
        assertEquals(listOf(rex.id, vera.id), started)
    }
}
