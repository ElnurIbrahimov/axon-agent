package me.rerere.rikkahub.ui.components.room

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.subagent.MemberLive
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
 * B7c - the crew's composer and task card: a 1:1 chat with a lead gets the "Crew task" chip alone;
 * a talk-only crew chat says before he sends that "Crew task: …" is answered as talk; the card
 * shows a paused task's question with Carry on, and what a crew helper is doing on its item.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewComposerRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private val lead = RoomPeer(
        id = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001"),
        name = "Marianne",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.OCHRE, dark = false),
    )
    private val scout = RoomPeer(
        id = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002"),
        name = "Scout",
        avatar = Avatar.Dummy,
        ink = AgentColors.ink(Kiln.SAGE, dark = false),
    )
    private val crew = RoomRoster(hostId = lead.id, members = listOf(lead, scout))

    private fun head(roster: RoomRoster, draft: String = "", social: Boolean = false, oneToOne: Boolean = false): () -> RoomComposerMode? {
        var armed by mutableStateOf<RoomComposerMode?>(null)
        compose.setContent {
            RoomComposerHead(
                roster = roster,
                config = RoomConfig(),
                draft = draft,
                armed = armed,
                onArm = { armed = it },
                onDisarm = { armed = null },
                social = social,
                oneToOne = oneToOne,
            )
        }
        return { armed }
    }

    @Test
    fun `a 1-1 chat with a lead offers the Crew task chip alone, and it arms a crew task`() {
        val armed = head(crew, oneToOne = true)
        listOf("Everyone", "Decide", "Whisper").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
        compose.onAllNodesWithText("Whoever has something to add").assertCountEquals(0)
        compose.onNodeWithText("Crew task").performClick()
        assertEquals(RoomComposerMode.TeamTask, armed())
        compose.onNodeWithContentDescription("Turn off Crew task").assertExists()
    }

    @Test
    fun `a talk-only crew chat says a crew task draft is answered as talk`() {
        head(crew, draft = "Crew task: compare three hotels", social = true)
        compose.onNodeWithText("Talk-only crew chat", substring = true).assertExists()
        compose.onAllNodesWithText("Crew task").assertCountEquals(0)
    }

    @Test
    fun `a talk-only crew chat says nothing over a plain draft, and work mode never says it`() {
        head(crew, draft = "what do you all think?", social = true)
        compose.onAllNodesWithText("Talk-only crew chat", substring = true).assertCountEquals(0)
    }

    @Test
    fun `in work mode a crew task draft gets no talk-only line`() {
        head(crew, draft = "Crew task: compare three hotels")
        compose.onAllNodesWithText("Talk-only crew chat", substring = true).assertCountEquals(0)
    }

    // ---- the task card ----

    private val row = RoomTaskEntity(
        id = "item-1",
        conversationId = "chat",
        title = "Find the opening hours",
        status = RoomTaskEntity.Status.CLAIMED.wire,
        ownerMember = scout.id.toString(),
        runId = "run-7",
        createdAtMs = 1,
        updatedAtMs = 1,
    )

    private fun task(phase: TeamPhase, question: String? = null) = TeamTaskState(
        id = "t1",
        goal = "Plan the museum visit",
        lead = lead.id.toString(),
        phase = phase,
        question = question,
        items = mapOf(row.id to TeamItem(assignee = scout.id.toString(), runId = "run-7")),
        helpers = true,
    )

    private fun card(task: TeamTaskState, roster: RoomRoster, helpers: Map<String, MemberLive> = emptyMap()): () -> Int {
        var carried = 0
        compose.setContent {
            TeamTaskCard(
                task = task,
                board = listOf(row),
                roster = roster,
                idle = true,
                onEnd = {},
                onCarryOn = { carried++ },
                helpers = helpers,
            )
        }
        return { carried }
    }

    @Test
    fun `a helper working an item shows what it is doing on the item's line`() {
        val live = MemberLive(runId = "run-7", agentName = "Scout", state = MemberState.TOOL, activity = "search_web", startedAtMs = 1)
        card(task(TeamPhase.RUNNING), crew, helpers = mapOf("run-7" to live))
        compose.onNodeWithText("Find the opening hours").assertExists()
        compose.onNodeWithText("Searching the web").assertExists()
    }

    @Test
    fun `a helper whose run ended leaves the item's line alone`() {
        // Its last word was a search, but the run is over: nothing to show as going on.
        val done = MemberLive(runId = "run-7", agentName = "Scout", state = MemberState.TOOL, activity = "search_web", startedAtMs = 1, endedAtMs = 2)
        card(task(TeamPhase.RUNNING), crew, helpers = mapOf("run-7" to done))
        compose.onAllNodesWithText("Searching the web").assertCountEquals(0)
    }

    @Test
    fun `a paused task shows its question and Carry on`() {
        val carried = card(task(TeamPhase.ASK_OWNER, question = "The crew used its turns. Carry on?"), crew)
        compose.onNodeWithText("The crew used its turns. Carry on?", substring = true).assertExists()
        compose.onNodeWithText("Crew task").assertExists()
        compose.onNodeWithText("Carry on").performClick()
        assertEquals(1, carried())
    }

    @Test
    fun `a 1-1 task whose crew is gone says so and offers End, never a Carry on that does nothing`() {
        var ended = 0
        compose.setContent {
            TeamTaskCard(
                task = task(TeamPhase.ASK_OWNER, question = "The crew used its turns. Carry on?"),
                board = listOf(row),
                roster = RoomRoster(hostId = lead.id, members = listOf(lead)),
                idle = true,
                onEnd = { ended++ },
                onCarryOn = {},
                crewGone = true,
            )
        }
        compose.onNodeWithText("The crew is gone", substring = true).assertExists()
        compose.onAllNodesWithText("Carry on").assertCountEquals(0)
        compose.onNodeWithText("End task").performClick()
        assertEquals(1, ended)
    }

    @Test
    fun `in a talk-only crew chat the note shows under the reply bar, not instead of it`() {
        compose.setContent {
            RoomComposerHead(
                roster = crew,
                config = RoomConfig(),
                draft = "Crew task: compare three hotels",
                armed = null,
                onArm = {},
                onDisarm = {},
                social = true,
                reply = RoomReplyTarget(messageId = Uuid.random(), speakerId = scout.id, snippet = "Gabala is cheaper"),
            )
        }
        compose.onNodeWithText("Gabala is cheaper", substring = true).assertExists()
        compose.onNodeWithText("Talk-only crew chat", substring = true).assertExists()
    }
}
