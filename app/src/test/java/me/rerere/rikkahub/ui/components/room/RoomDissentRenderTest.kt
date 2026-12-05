package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.ui.Reaction
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomAgreement
import me.rerere.rikkahub.room.RoomAgreementKind
import me.rerere.rikkahub.room.RoomClosingChip
import me.rerere.rikkahub.room.RoomCommit
import me.rerere.rikkahub.room.RoomIndependence
import me.rerere.rikkahub.room.RoomRoundLine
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

/** C1 on screen: "dissents" by a lone dissenter's name, the round's line, "Hear X out", and the word after "agrees". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomDissentRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val axon = RoomPeer(Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"), "Axon", Avatar.Dummy, AgentColors.ink(Kiln.OCHRE, dark = false))
    private val rex = RoomPeer(Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"), "Rex", Avatar.Dummy, AgentColors.ink(Kiln.PLUM, dark = false))
    private val juno = RoomPeer(Uuid.parse("cccccccc-0000-0000-0000-000000000003"), "Juno", Avatar.Dummy, AgentColors.ink(Kiln.SAGE, dark = false))
    private val roster = RoomRoster(hostId = axon.id, members = listOf(axon, rex, juno))

    private fun summary(dissenter: Uuid?) = RoomRoundSummary(
        anchorId = Uuid.random(),
        agreeing = listOf(juno.id, axon.id),
        answered = listOf(axon.id, rex.id),
        seconds = 21,
        receipts = emptyList(),
        canSumUp = false,
        split = false,
        wasVote = false,
        question = "Where should we stay?",
        dissenter = dissenter,
        canHearOut = dissenter != null,
    )

    @Test
    fun `a lone dissenter's reply says so by its name`() {
        compose.setContent {
            RoomRunRow(speaker = rex, head = true, working = false, answering = null, modelLine = null, dissents = true) {
                Text("The Alfama is loud at night.")
            }
        }
        compose.onNodeWithText("Rex").assertExists()
        compose.onNodeWithText("dissents").assertExists()
        compose.onNodeWithText("The Alfama is loud at night.").assertExists()
    }

    @Test
    fun `the closing line names the dissent and offers to hear it out`() {
        val summary = summary(dissenter = rex.id)
        val tapped = mutableListOf<RoomClosingChip>()
        compose.setContent {
            RoomClosingLine(
                summary = summary,
                roster = roster,
                chips = summary.chips(disagreement = false),
                onChip = { tapped += it },
                roundLine = RoomRoundLine(agree = 2, makers = 2, sources = 0, dissenter = rex.id),
            )
        }
        compose.onNodeWithText("2 agree · Rex dissents").assertExists()
        compose.onNodeWithText("Hear Rex out").performClick()
        assertEquals(listOf(RoomClosingChip.HEAR_OUT), tapped)
    }

    @Test
    fun `one source between them reads as a warning line`() {
        val summary = summary(dissenter = null)
        compose.setContent {
            RoomClosingLine(
                summary = summary,
                roster = roster,
                chips = emptyList(),
                onChip = {},
                roundLine = RoomRoundLine(agree = 2, makers = 2, sources = 1),
            )
        }
        compose.onNodeWithText("2 agree · 1 source between them").assertExists()
    }

    @Test
    fun `the agree fold says how they came to agree`() {
        val target = Uuid.random()
        val agreements = mapOf(
            RoomIndependence.key(target, rex.id.toString()) to RoomAgreement(target, rex.id, axon.id, RoomAgreementKind.INDEPENDENTLY),
            RoomIndependence.key(target, juno.id.toString()) to RoomAgreement(target, juno.id, axon.id, RoomAgreementKind.AFTER_READING),
        )
        compose.setContent {
            CompositionLocalProvider(LocalRoomRoster provides roster, LocalRoomAgreements provides agreements) {
                RoomReactionRow(
                    reactions = listOf(
                        Reaction(RoomCommit.AGREE_EMOJI, rex.id.toString(), kind = "dup"),
                        Reaction(RoomCommit.AGREE_EMOJI, juno.id.toString(), kind = "agree"),
                    ),
                    messageId = target,
                )
            }
        }
        compose.onNodeWithText("Rex agrees · independently").assertExists()
        compose.onNodeWithText("Juno agrees · after reading Axon").assertExists()
    }
}
