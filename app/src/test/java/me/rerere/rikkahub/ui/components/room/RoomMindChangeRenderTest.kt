package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** C2 on screen: "Vera changed their mind · was: …" on the reply, and what the sheet says moved it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomMindChangeRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val axon = RoomPeer(Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"), "Axon", Avatar.Dummy, AgentColors.ink(Kiln.OCHRE, dark = false))
    private val rex = RoomPeer(Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"), "Rex", Avatar.Dummy, AgentColors.ink(Kiln.PLUM, dark = false))
    private val vera = RoomPeer(Uuid.parse("dddddddd-0000-0000-0000-000000000004"), "Vera", Avatar.Dummy, AgentColors.ink(Kiln.SAGE, dark = false))
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex, vera))

    @Test
    fun `the mark names the member and what it was, and a tap opens it`() {
        var taps = 0
        compose.setContent { RoomMindChangeLine(peer = vera, was = "wait for Q2 data", onClick = { taps++ }) }
        compose.onNodeWithText("Vera changed their mind · was: wait for Q2 data").assertExists().performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `with no earlier view the mark says only that it changed`() {
        compose.setContent { RoomMindChangeLine(peer = vera, was = null, onClick = {}) }
        compose.onNodeWithText("Vera changed their mind").assertExists()
    }

    @Test
    fun `the sheet shows the first answer, the colleague's sentence by name, and the label`() {
        compose.setContent {
            RoomMindChangeDetails(
                first = "Wait for the Q2 data.",
                explanation = RoomMindChange.Explanation(RoomMindChange.NEW_FACT, "Churn fell to 2% in October.", rex.id),
                reading = false,
                roster = roster,
            )
        }
        compose.onNodeWithText("First answer").assertExists()
        compose.onNodeWithText("Wait for the Q2 data.").assertExists()
        compose.onNodeWithText("Churn fell to 2% in October.", substring = true).assertExists()
        compose.onNodeWithText("Rex").assertExists()
        compose.onNodeWithText("New fact").assertExists()
    }

    @Test
    fun `a label with no sentence shows on its own`() {
        compose.setContent {
            RoomMindChangeDetails(
                first = "Wait for the Q2 data.",
                explanation = RoomMindChange.Explanation(RoomMindChange.MAJORITY, null, null),
                reading = false,
                roster = roster,
            )
        }
        compose.onNodeWithText("Went with the majority").assertExists()
    }

    @Test
    fun `when the call could not tell, the sheet says so under the first answer`() {
        compose.setContent { RoomMindChangeDetails(first = "Wait for the Q2 data.", explanation = null, reading = false, roster = roster) }
        compose.onNodeWithText("Wait for the Q2 data.").assertExists()
        compose.onNodeWithText("Couldn't tell what changed it").assertExists()
    }
}
