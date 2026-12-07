package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** M7e - Decide: every member votes blind, the round ends with a tally. */
class RoomDecideTest {

    private val sam = Uuid.random()
    private val ana = Uuid.random()
    private val bob = Uuid.random()

    @Test
    fun `a decide message is a question in three languages`() {
        assertTrue(RoomDecide.isQuestion("Decide: Bolt or Uber for the airport?"))
        assertTrue(RoomDecide.isQuestion("qərar: hansı mənzil?"))
        assertTrue(RoomDecide.isQuestion("Решить - какой ноутбук?"))
        assertFalse(RoomDecide.isQuestion("We should decide later"))
        assertEquals("Bolt or Uber for the airport?", RoomDecide.question("Decide: Bolt or Uber for the airport?"))
    }

    @Test
    fun `everyone is woken for a vote, each blind, and the cue asks for three lines`() {
        val plan = RoomInTurn.plan(
            WaveInput(text = "Decide: Bolt or Uber?", members = listOf(sam, ana, bob), hostId = sam, names = mapOf(sam to "Sam", ana to "Ana", bob to "Bob"), ownerName = "Dana"),
        )
        val wakes = (plan as RoomTurnPlan.Turns).wakes
        assertEquals(setOf(sam, ana, bob), wakes.map { it.member }.toSet())
        assertTrue(wakes.all { it.reason == WakeReason.EVERYONE })
        assertTrue("nobody reads the others' votes", wakes.all { RoomInTurn.kindOf(it, first = false) == RoomMemberTurn.Kind.WAVE })
        val cue = RoomPreamble.cue(RoomCue(WakeReason.EVERYONE, ownerName = "Dana", leadName = "Sam", note = RoomDecide.NOTE))
        assertTrue(cue, cue.contains("CHOICE: <the option you pick"))
        assertTrue(cue, cue.contains("do not read or wait for your colleagues"))
        val plain = RoomPreamble.cue(RoomCue(WakeReason.EVERYONE, ownerName = "Dana", leadName = "Sam"))
        assertFalse(plain.contains("CHOICE:"))
    }

    @Test
    fun `votes are read and tallied, most votes first`() {
        assertEquals(RoomDecide.Vote("Bolt", 80, "cheaper at night"), RoomDecide.parseVote("**CHOICE:** Bolt.\nCONFIDENCE: 80%\nWHY: cheaper at night"))
        assertNull(RoomDecide.parseVote("I think Bolt"))
        val messages = listOf(
            UIMessage.user("Decide: Bolt or Uber?"),
            UIMessage.assistant("CHOICE: Bolt\nCONFIDENCE: 80%\nWHY: cheaper"),
            UIMessage.assistant("CHOICE: uber\nCONFIDENCE: 60%\nWHY: more cars"),
            UIMessage.assistant("CHOICE: bolt\nCONFIDENCE: 70%\nWHY: faster pickup"),
            UIMessage.user("thanks"),
            UIMessage.assistant("You're welcome"),
        )
        val tallies = RoomDecide.tallies(messages)
        val tally = tallies.getValue(messages[3].id.toString())
        assertEquals(1, tallies.size)
        assertEquals("Bolt or Uber?", tally.question)
        assertEquals(3, tally.voters)
        assertEquals(listOf("Bolt", "uber"), tally.options.map { it.choice })
        assertEquals(2, tally.options[0].votes)
        assertEquals(75, tally.options[0].meanConfidence)
        assertEquals(listOf("cheaper", "faster pickup"), tally.options[0].reasons)
    }

    private fun vote(member: Uuid, text: String, model: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        modelId = model,
    )

    @Test
    fun `the same option in more words is one option`() {
        val tally = RoomDecide.tally(
            "Where?",
            listOf(
                RoomDecide.Vote("Gabala, closer to Baku", 70, null),
                RoomDecide.Vote("Baku", 60, null),
                RoomDecide.Vote("gabala", 90, null),
            ),
        )
        assertEquals(listOf("gabala", "Baku"), tally.options.map { it.choice })
        assertEquals(listOf(2, 1), tally.options.map { it.votes })
    }

    @Test
    fun `each member votes once, with its first answer`() {
        val messages = listOf(
            UIMessage.user("Decide: Bolt or Uber?"),
            vote(sam, "CHOICE: Bolt\nCONFIDENCE: 80%"),
            vote(ana, "CHOICE: Uber\nCONFIDENCE: 60%"),
            // A later turn of Sam's (a hand-off) has read the others: not a second vote.
            vote(sam, "CHOICE: Uber\nCONFIDENCE: 90%"),
        )
        val tally = RoomDecide.tallies(messages).values.single()
        assertEquals(2, tally.voters)
        assertEquals(listOf(1, 1), tally.options.map { it.votes })
        assertEquals(80, tally.options.single { it.choice == "Bolt" }.meanConfidence)
    }

    @Test
    fun `votes from one model are marked as not independent`() {
        val deepseek = Uuid.random()
        fun round(vararg models: Uuid?) = RoomDecide.tallies(
            listOf(UIMessage.user("Decide: Bolt or Uber?")) +
                listOf(sam, ana, bob).zip(models.toList()).map { (member, model) -> vote(member, "CHOICE: Bolt", model) },
        ).values.single()
        assertTrue(round(deepseek, deepseek, deepseek).sameModel)
        assertFalse(round(deepseek, Uuid.random(), deepseek).sameModel)
        assertFalse(round(null, null, null).sameModel)
    }

    @Test
    fun `the catch-up's pick and the tally card read the votes one way`() {
        val round = listOf(
            vote(sam, "CHOICE: Gabala, closer to Baku\nCONFIDENCE: 70%"),
            vote(ana, "CHOICE: gabala\nCONFIDENCE: 60%"),
            vote(bob, "CHOICE: Sheki\nCONFIDENCE: 90%"),
            // A later turn of Sam's has read the others: not a second vote.
            vote(sam, "CHOICE: Sheki\nCONFIDENCE: 90%"),
        )
        val tally = RoomDecide.tallies(listOf(UIMessage.user("Decide: where?")) + round).values.single()
        val pick = RoomDecide.pick(round, hostId = sam)!!
        assertEquals(tally.options.first().choice, pick.choice)
        assertEquals("gabala", pick.choice)
        assertEquals(tally.options.first().votes, pick.members.size)
        assertEquals(listOf(sam, ana), pick.members)

        // Two options level at the top: the card lists both, the pick names none.
        assertNull(RoomDecide.pick(round.take(1) + round[2], hostId = sam))
    }

    @Test
    fun `an untagged reply votes on its own, as on the tally card`() {
        val round = listOf(UIMessage.assistant("CHOICE: Bolt"), UIMessage.assistant("CHOICE: bolt"), vote(ana, "CHOICE: Uber"))
        val tally = RoomDecide.tallies(listOf(UIMessage.user("Decide: Bolt or Uber?")) + round).values.single()
        assertEquals(2, tally.options.first().votes)
        val pick = RoomDecide.pick(round, hostId = sam)!!
        assertEquals("Bolt", pick.choice)
        // An untagged reply is the host's.
        assertEquals(listOf(sam), pick.members)
    }

    @Test
    fun `an aside's line landing mid-vote ends no vote, and the card sits under the last vote`() {
        val line = RoomAside.line(Uuid.random(), listOf(ana), "Ana", "Bolt is cheaper after ten")
        val last = vote(bob, "CHOICE: Uber\nCONFIDENCE: 60%")
        val messages = listOf(
            UIMessage.user("Decide: Bolt or Uber?"),
            vote(sam, "CHOICE: Bolt\nCONFIDENCE: 80%"),
            line,
            vote(ana, "CHOICE: bolt\nCONFIDENCE: 70%"),
            last,
        )
        val tallies = RoomDecide.tallies(messages)

        assertEquals(listOf(last.id.toString()), tallies.keys.toList())
        val tally = tallies.getValue(last.id.toString())
        assertEquals("Bolt or Uber?", tally.question)
        assertEquals("every vote counts, the ones after the line too", 3, tally.options.sumOf { it.votes })
        assertEquals(2, tally.options.first().votes)
    }
}
