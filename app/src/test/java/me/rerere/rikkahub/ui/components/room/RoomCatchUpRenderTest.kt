package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomCatchUpCard
import me.rerere.rikkahub.room.RoomCatchUpSettled
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** C4 on screen: the "Since you left" card at the top of a room. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomCatchUpRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private fun peer(id: String, name: String, kiln: Kiln) =
        RoomPeer(Uuid.parse(id), name, Avatar.Dummy, AgentColors.ink(kiln, dark = false))

    private val axon = peer("aaaaaaaa-0000-0000-0000-000000000001", "Axon", Kiln.OCHRE)
    private val rex = peer("bbbbbbbb-0000-0000-0000-000000000002", "Rex", Kiln.PLUM)
    private val vera = peer("cccccccc-0000-0000-0000-000000000003", "Vera", Kiln.SAGE)
    private val juno = peer("dddddddd-0000-0000-0000-000000000004", "Juno", Kiln.OCHRE)
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex, vera, juno))

    @Test
    fun `the card says what happened, shows who spoke, and a tap opens the first new message`() {
        var opened = 0
        val card = RoomCatchUpCard(
            rounds = 2,
            settled = RoomCatchUpSettled.Picked(listOf(rex.id, vera.id), "Bolt"),
            waiting = 1,
            faces = listOf(axon.id, rex.id, vera.id, juno.id),
            moreFaces = 2,
            firstId = Uuid.random(),
        )
        compose.setContent {
            CatchUpCard(card = card, roster = roster, onOpen = { opened++ })
        }
        compose.onNodeWithText("Since you left · 2 rounds · Rex and Vera picked Bolt · 1 question waits for you", useUnmergedTree = true)
            .assertExists()
        compose.onNodeWithText("+2", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Since you left", substring = true)
            .assertHasClickAction()
            .performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `one round, nothing settled and nothing waiting reads short`() {
        val card = RoomCatchUpCard(rounds = 1, settled = null, waiting = 0, faces = listOf(rex.id), moreFaces = 0, firstId = Uuid.random())
        compose.setContent {
            CatchUpCard(card = card, roster = roster, onOpen = {})
        }
        compose.onNodeWithText("Since you left · 1 round", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("+", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }
}
