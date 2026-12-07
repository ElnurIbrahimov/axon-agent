package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomClosingChip
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMemberReceipt
import me.rerere.rikkahub.room.RoomRoundSummary
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** Plain words on screen: the empty room shows its people, a settled round one quiet line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomPlainWordsRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val axon = RoomPeer(
        id = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"),
        name = "Axon",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.OCHRE, dark = false),
        role = "Runs the house, knows your week",
    )
    private val rex = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Rex",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.PLUM, dark = false),
        role = "Sceptic, numbers first",
    )
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex))

    @Test
    fun `the empty room introduces its people, not the mechanics`() {
        var filled = ""
        compose.setContent {
            RoomHero(roster = roster, showStarters = true, onStarter = { filled = it })
        }
        compose.onNodeWithText("Sceptic, numbers first").assertExists()
        compose.onNodeWithText("Runs the house, knows your week").assertExists()
        compose.onAllNodesWithText("Ask everyone").assertCountEquals(0)
        compose.onAllNodesWithText("Start a team task").assertCountEquals(0)
        compose.onAllNodesWithText("answers at once", substring = true).assertCountEquals(0)

        compose.onNodeWithText("Rex").performClick()
        assertEquals("@Rex ", filled)
    }

    @Test
    fun `a settled round closes with one line, its chips, and a receipt on long-press`() {
        val summary = RoomRoundSummary(
            anchorId = Uuid.random(),
            agreeing = listOf(rex.id, axon.id),
            answered = listOf(axon.id),
            seconds = 38,
            receipts = listOf(RoomMemberReceipt(rex.id.toString(), ms = 14_000, costUsd = 0.004)),
            canSumUp = true,
            split = false,
            wasVote = false,
            question = "Gabala or Sheki?",
        )
        val tapped = mutableListOf<RoomClosingChip>()
        compose.setContent {
            RoomClosingLine(
                summary = summary,
                roster = roster,
                chips = summary.chips(disagreement = true),
                onChip = { tapped += it },
            )
        }
        compose.onNodeWithText("Settled · Rex and Axon agree · 38s").assertExists()
        compose.onAllNodesWithText("$", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Hear", substring = true).assertCountEquals(0)

        compose.onNodeWithText("Decide").performClick()
        compose.onNodeWithText("Sum up").performClick()
        assertEquals(listOf(RoomClosingChip.DECIDE, RoomClosingChip.SUM_UP), tapped)

        compose.onNodeWithText("Settled · Rex and Axon agree · 38s").performTouchInput { longClick() }
        compose.onNodeWithText("Rex · 14s · $0.004").assertExists()
    }

    @Test
    fun `the To-line says who answers by the hard rules, and leaves the rest to the room`() {
        var draft by androidx.compose.runtime.mutableStateOf("plan the weekend")
        compose.setContent {
            RoomToLine(roster = roster, draft = draft, config = RoomConfig())
        }
        compose.onNodeWithText("Whoever has something to add").assertExists()
        compose.onAllNodesWithText("quick pick", substring = true).assertCountEquals(0)
        draft = "@Rex plan the weekend"
        compose.onNodeWithText("Rex").assertExists()
        compose.onAllNodesWithText("Whoever has something to add").assertCountEquals(0)
    }

    @Test
    fun `over today's budget the To-line shows the host alone, until he lets everyone answer once`() {
        val spent = RoomConfig(spend = me.rerere.rikkahub.room.RoomSpend(day = java.time.LocalDate.now().toString(), usd = 100.0))
        var once by androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            RoomToLine(roster = roster, draft = "plan the weekend", config = spent, allowedOnce = once)
        }
        compose.onNodeWithText("Axon").assertExists()
        compose.onAllNodesWithText("Whoever has something to add").assertCountEquals(0)
        once = true
        compose.onNodeWithText("Whoever has something to add").assertExists()
    }
}
