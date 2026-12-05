package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** Room faces render (the painted face under Robolectric), stay decorative, and never draw an emoji. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentFaceRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val rex = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Rex",
        avatar = Avatar.Emoji("🔎"),
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
    )

    @Test
    fun `a run's first message shows the speaker's face and still says who wrote it`() {
        compose.setContent {
            MaterialTheme {
                RoomRunRow(speaker = rex, head = true, working = false, answering = null, modelLine = null) {}
            }
        }
        compose.onNodeWithText("Rex").assertExists()
        compose.onAllNodesWithText("🔎", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `a face alone is decorative`() {
        compose.setContent {
            MaterialTheme { AgentFace(peer = rex, size = 30.dp, visible = true) }
        }
        // TalkBack reads the merged tree: the painted initial is cleared there.
        compose.onAllNodesWithText("R").assertCountEquals(0)
        // The emoji is not drawn at all.
        compose.onAllNodesWithText("🔎", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `the room's top bar still names the room while its faces are shown`() {
        val roster = RoomRoster(hostId = rex.id, members = listOf(rex))
        compose.setContent {
            MaterialTheme {
                RoomTopBarTitle(
                    chatTitle = "",
                    purpose = "Sparring pair",
                    roster = roster,
                    presence = me.rerere.rikkahub.room.RoomPresence.EMPTY,
                    onOpenRoom = {},
                    onOpenOptions = {},
                    onLetSpeak = {},
                    visible = true,
                )
            }
        }
        compose.onNodeWithText("Sparring pair").assertExists()
        compose.onAllNodesWithText("🔎", useUnmergedTree = true).assertCountEquals(0)
    }
}
