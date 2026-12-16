package me.rerere.rikkahub.ui.pages.chat.room

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.ui.components.room.RoomPeer
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7c - what sits above the composer for a crew task (`CrewTaskBars`, called by RoomComposerBars):
 * the card in a crew chat and in a 1:1 chat with a lead, the 1:1 "Crew task" chip only while its
 * crew can work (and not in a sub-agent's log or an aside), the crew-gone card with End only; and
 * the crew chat sheet's "Bring the crew in".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewTaskBarsRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val lead = RoomPeer(Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"), "Marianne", Avatar.Dummy, AgentColors.ink(Kiln.OCHRE, dark = false))
    private val scout = RoomPeer(Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"), "Scout", Avatar.Dummy, AgentColors.ink(Kiln.SAGE, dark = false))
    private val crew = RoomRoster(hostId = lead.id, members = listOf(lead, scout))
    private val leadAlone = RoomRoster(hostId = lead.id, members = listOf(lead))

    private fun task(phase: TeamPhase = TeamPhase.ASK_OWNER, chatOrTask: String? = null) = TeamTaskState(
        id = "t1",
        goal = "Plan the museum visit",
        lead = lead.id.toString(),
        phase = phase,
        question = "Waiting for your OK on the booking.",
        chatOrTask = chatOrTask,
    )

    private class Taps {
        var armed: RoomComposerMode? = null
        var carried = 0
        var ended = 0
    }

    private fun show(
        roomRoster: RoomRoster?,
        crewRoster: RoomRoster?,
        task: TeamTaskState?,
        canWork: Boolean,
        gone: Boolean = false,
    ): Taps {
        val taps = Taps()
        compose.setContent {
            var armed by remember { mutableStateOf<RoomComposerMode?>(null) }
            CrewTaskBars(
                roomRoster = roomRoster,
                crewRoster = crewRoster,
                crewCanWork = canWork,
                crewGone = gone,
                task = task,
                board = emptyList(),
                idle = true,
                helpers = emptyMap(),
                config = RoomConfig(),
                armed = armed,
                onArm = {
                    armed = it
                    taps.armed = it
                },
                onDisarm = { armed = null },
                onEnd = { taps.ended++ },
                onCarryOn = { taps.carried++ },
                onTaskOrChat = {},
            )
        }
        return taps
    }

    @Test
    fun `a 1-1 chat with a crew shows its paused task's question with Carry on, and the Crew task chip`() {
        val taps = show(roomRoster = null, crewRoster = crew, task = task(), canWork = true)

        compose.onNodeWithText("Waiting for your OK on the booking.", substring = true).assertExists()
        compose.onNodeWithText("Carry on").performClick()
        assertEquals(1, taps.carried)
        compose.onAllNodesWithText("Crew task").assertCountEquals(2)
        compose.onAllNodesWithText("Crew task")[1].performClick()
        assertEquals(RoomComposerMode.TeamTask, taps.armed)
    }

    @Test
    fun `a 1-1 chat with a crew and no task shows the chip alone`() {
        show(roomRoster = null, crewRoster = crew, task = null, canWork = true)

        compose.onNodeWithText("Crew task").assertExists()
        compose.onAllNodesWithText("Carry on").assertCountEquals(0)
    }

    @Test
    fun `no chip where the crew cannot work, nor in a sub-agent's log or an aside`() {
        show(roomRoster = null, crewRoster = crew, task = null, canWork = false)

        compose.onAllNodesWithText("Crew task").assertCountEquals(0)
    }

    @Test
    fun `a 1-1 task whose crew is gone offers End only`() {
        val taps = show(roomRoster = null, crewRoster = leadAlone, task = task(), canWork = false, gone = true)

        compose.onNodeWithText("The crew is gone", substring = true).assertExists()
        compose.onAllNodesWithText("Carry on").assertCountEquals(0)
        compose.onNodeWithText("End task").performClick()
        assertEquals(1, taps.ended)
    }

    @Test
    fun `only a crew chat asks Part of the task or just chat`() {
        show(roomRoster = crew, crewRoster = null, task = task(TeamPhase.RUNNING, chatOrTask = "m1"), canWork = false)
        compose.onNodeWithText("Just chat").assertExists()
    }

    @Test
    fun `a 1-1 never asks Part of the task or just chat`() {
        show(roomRoster = null, crewRoster = crew, task = task(TeamPhase.RUNNING, chatOrTask = "m1"), canWork = true)
        compose.onAllNodesWithText("Just chat").assertCountEquals(0)
    }

    // ---- the crew chat sheet ----

    private fun sheet(onBringCrewIn: (() -> Unit)?) {
        val marianne = Assistant(id = lead.id, name = "Marianne")
        compose.setContent {
            RoomSettingsSheet(
                mode = RoomMode.NONE,
                members = listOf(marianne),
                hostId = marianne.id,
                available = emptyList(),
                onModeChange = {},
                onAdd = {},
                onRemove = {},
                onHostChange = {},
                onEndRoom = {},
                onDismiss = {},
                onBringCrewIn = onBringCrewIn,
            )
        }
    }

    @Test
    fun `the crew chat sheet of a 1-1 with a crew brings the crew in`() {
        var brought = 0
        sheet { brought++ }
        compose.onNodeWithText("Bring the crew in").performClick()
        assertEquals(1, brought)
    }

    @Test
    fun `without a crew the sheet offers no Bring the crew in`() {
        sheet(null)
        compose.onAllNodesWithText("Bring the crew in").assertCountEquals(0)
    }
}
