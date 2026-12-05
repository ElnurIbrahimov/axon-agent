package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.room.RoomComposerArm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The composer's chips: an armed mode sends exactly what typing its prefix sends. */
class RoomComposerModeTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val members = listOf(axon, rex, juno)
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno")

    private fun text(value: String) = listOf(UIMessagePart.Text(value))

    private fun sent(mode: RoomComposerMode?, typed: String) = RoomComposer.outgoing(mode, text(typed))

    private fun textOf(outgoing: RoomOutgoing) =
        outgoing.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private fun plan(outgoing: RoomOutgoing) = RoomWavePlanner.plan(
        WaveInput(
            text = textOf(outgoing),
            members = members,
            hostId = axon,
            names = names,
            ownerName = "Sam",
            whisperTo = outgoing.whisperTo,
            leadFirst = true,
        )
    )

    // ---- each mode, the same as its typed prefix ----

    @Test
    fun `nothing armed sends the draft as it is`() {
        val parts = text("plan the weekend") + UIMessagePart.Image("file:///photo.jpg")
        assertEquals(RoomOutgoing(parts), RoomComposer.outgoing(null, parts))
    }

    @Test
    fun `Decide sends what typing Decide colon sends, and the room votes`() {
        val armed = sent(RoomComposerMode.Decide, "Gabala or Sheki?")
        assertEquals(sent(null, "Decide: Gabala or Sheki?"), armed)
        assertTrue(RoomDecide.isQuestion(textOf(armed)))
        assertEquals("Gabala or Sheki?", RoomDecide.question(textOf(armed)))
        assertEquals(plan(sent(null, "Decide: Gabala or Sheki?")), plan(armed))
        val wakes = (plan(armed) as WavePlan.Wake).wakes
        assertEquals(members.toSet(), wakes.map { it.member }.toSet())
        assertTrue(wakes.all { it.reason == WakeReason.EVERYONE })
    }

    @Test
    fun `Team task sends what typing Team task colon sends`() {
        val armed = sent(RoomComposerMode.TeamTask, "plan the weekend")
        assertEquals(sent(null, "Team task: plan the weekend"), armed)
        assertEquals("plan the weekend", RoomTaskFlow.goalOf(textOf(armed)))
        assertNull(armed.whisperTo)
    }

    @Test
    fun `Everyone sends what typing @everyone sends, and every member answers`() {
        val armed = sent(RoomComposerMode.Everyone, "where do we eat tonight?")
        assertEquals(sent(null, "@everyone where do we eat tonight?"), armed)
        assertEquals(plan(sent(null, "@everyone where do we eat tonight?")), plan(armed))
        val wakes = (plan(armed) as WavePlan.Wake).wakes
        assertEquals(members, wakes.map { it.member })
        assertTrue(wakes.all { it.reason == WakeReason.EVERYONE })
    }

    @Test
    fun `Whisper keeps the text and goes to its member alone, as the To-line whisper does`() {
        val armed = sent(RoomComposerMode.Whisper(rex), "is Axon right about the budget?")
        assertEquals(RoomOutgoing(text("is Axon right about the budget?"), whisperTo = rex), armed)
        val wakes = (plan(armed) as WavePlan.Wake).wakes
        assertEquals(listOf(rex), wakes.map { it.member })
        assertEquals(WakeReason.WHISPER, wakes.single().reason)
    }

    @Test
    fun `attachments stay, and an armed send with no text is the bare prefix, as typed`() {
        val photo = UIMessagePart.Image("file:///photo.jpg")
        assertEquals(
            RoomOutgoing(text("Decide: which one?") + photo),
            RoomComposer.outgoing(RoomComposerMode.Decide, text("which one?") + photo),
        )
        assertEquals(
            RoomComposer.outgoing(null, text("@everyone ") + photo),
            RoomComposer.outgoing(RoomComposerMode.Everyone, listOf(photo)),
        )
        assertEquals(RoomOutgoing(listOf(photo), whisperTo = rex), RoomComposer.outgoing(RoomComposerMode.Whisper(rex), listOf(photo)))
    }

    // ---- a prefix typed while a mode is armed: the armed mode wins, the prefix stays as text ----

    @Test
    fun `Decide armed with Team task typed is a vote about the words Team task`() {
        val armed = sent(RoomComposerMode.Decide, "Team task: plan the weekend")
        assertEquals("Decide: Team task: plan the weekend", textOf(armed))
        assertTrue(RoomDecide.isQuestion(textOf(armed)))
        assertEquals("Team task: plan the weekend", RoomDecide.question(textOf(armed)))
        assertNull(RoomTaskFlow.goalOf(textOf(armed)))
    }

    @Test
    fun `Team task armed with Decide typed is a team task, not a vote`() {
        val armed = sent(RoomComposerMode.TeamTask, "Decide: Gabala or Sheki?")
        assertEquals("Decide: Gabala or Sheki?", RoomTaskFlow.goalOf(textOf(armed)))
        assertFalse(RoomDecide.isQuestion(textOf(armed)))
    }

    @Test
    fun `Everyone armed with Decide or Team task typed is a plain question to everyone`() {
        val vote = sent(RoomComposerMode.Everyone, "Decide: Gabala or Sheki?")
        assertEquals("@everyone Decide: Gabala or Sheki?", textOf(vote))
        assertFalse(RoomDecide.isQuestion(textOf(vote)))
        assertTrue((plan(vote) as WavePlan.Wake).wakes.all { it.reason == WakeReason.EVERYONE })

        val task = sent(RoomComposerMode.Everyone, "Team task: plan the weekend")
        assertNull(RoomTaskFlow.goalOf(textOf(task)))
    }

    @Test
    fun `Decide armed with Decide typed again keeps the typed one as text`() {
        val armed = sent(RoomComposerMode.Decide, "Decide: Gabala or Sheki?")
        assertEquals("Decide: Decide: Gabala or Sheki?", textOf(armed))
        assertEquals("Decide: Gabala or Sheki?", RoomDecide.question(textOf(armed)))
    }

    @Test
    fun `Whisper armed with a prefix typed stays a whisper to its member`() {
        val vote = sent(RoomComposerMode.Whisper(rex), "Decide: Gabala or Sheki?")
        assertEquals(RoomOutgoing(text("Decide: Gabala or Sheki?"), whisperTo = rex), vote)
        assertEquals(listOf(rex), (plan(vote) as WavePlan.Wake).wakes.map { it.member })

        val everyone = sent(RoomComposerMode.Whisper(rex), "@everyone hello")
        assertEquals(listOf(rex), (plan(everyone) as WavePlan.Wake).wakes.map { it.member })
    }

    @Test
    fun `Whisper armed with Team task typed stays a whisper, and the words stay text`() {
        val task = sent(RoomComposerMode.Whisper(rex), "Team task: plan the weekend")
        assertEquals(RoomOutgoing(text("Team task: plan the weekend"), whisperTo = rex), task)
        // The text still reads as a goal, but a whisper never starts the team's work
        // (runIfTeamTask returns before reading it) and only Rex is woken.
        assertEquals(listOf(rex), (plan(task) as WavePlan.Wake).wakes.map { it.member })
        assertEquals(WakeReason.WHISPER, (plan(task) as WavePlan.Wake).wakes.single().reason)
    }

    // ---- which chips a room offers ----

    @Test
    fun `a room where everyone answers at once offers all four chips, a room that takes turns only Everyone`() {
        assertEquals(
            listOf(RoomComposerChip.EVERYONE, RoomComposerChip.DECIDE, RoomComposerChip.WHISPER, RoomComposerChip.TEAM_TASK),
            RoomComposer.chips(parallel = true),
        )
        assertEquals(listOf(RoomComposerChip.EVERYONE), RoomComposer.chips(parallel = false))
    }

    // ---- arming ----

    @Test
    fun `one mode at a time, and a send spends it`() {
        val arm = RoomComposerArm()
        arm.arm(RoomComposerMode.Decide)
        arm.arm(RoomComposerMode.TeamTask)
        assertEquals(RoomComposerMode.TeamTask, arm.mode)

        assertEquals(sent(null, "Team task: plan the weekend"), arm.send(text("plan the weekend")))
        assertNull("the mode clears after sending", arm.mode)
        assertEquals(RoomOutgoing(text("and the budget")), arm.send(text("and the budget")))
    }

    @Test
    fun `a reply takes a public mode's place, but never an armed whisper's`() {
        val arm = RoomComposerArm()
        listOf(RoomComposerMode.Everyone, RoomComposerMode.Decide, RoomComposerMode.TeamTask).forEach { mode ->
            arm.arm(mode)
            assertTrue("$mode gives way to the reply", arm.yieldToReply())
            assertNull(arm.mode)
        }
        assertTrue("nothing armed: the reply takes the bar", arm.yieldToReply())

        arm.arm(RoomComposerMode.Whisper(rex))
        assertFalse("the private draft must not go to the room", arm.yieldToReply())
        assertEquals(RoomComposerMode.Whisper(rex), arm.mode)
        assertEquals(rex, arm.send(text("just between us")).whisperTo)
    }

    @Test
    fun `the cross disarms and the draft is sent as he typed it`() {
        val arm = RoomComposerArm()
        arm.arm(RoomComposerMode.Whisper(rex))
        arm.disarm()
        assertNull(arm.mode)
        assertEquals(RoomOutgoing(text("Gabala or Sheki?")), arm.send(text("Gabala or Sheki?")))
    }

    // ---- the closing line's Decide chip and "Run as team task" arm their mode ----

    @Test
    fun `Run as team task, armed with the goal, sends what its old Team task colon draft sent`() {
        assertEquals(sent(null, "Team task: compare three hotels"), sent(RoomComposerMode.TeamTask, "compare three hotels"))
    }

    @Test
    fun `the closing line's Decide chip, armed, sends what its old Decide colon draft sent`() {
        assertEquals(
            sent(null, "Decide: Gabala or Sheki? and the budget"),
            sent(RoomComposerMode.Decide, RoomDecide.draft("Gabala or Sheki?", "and the budget")),
        )
    }
}
