package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A name called without the @ ("Leoni?", "hey Leonie"): how a member's hand-off and a thank-you's
 * heart find the one called. Whom his own messages are for, the room's router reads.
 */
class RoomVocativeTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val members = listOf(marianne, leonie, vera)
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie Whitfield", vera to "Vera")

    private fun called(text: String) = RoomVocative.addressed(text, members, names)

    @Test
    fun `a name one letter off still calls her`() {
        assertEquals(listOf(leonie), called("Leoni?"))
    }

    @Test
    fun `a first name after a greeting calls that member`() {
        assertEquals(listOf(leonie), called("hey Leonie how was your day today"))
        assertEquals(listOf(marianne), called("hi marianne, quick question about tomorrow"))
    }

    @Test
    fun `a name at the end calls that member`() {
        assertEquals(listOf(vera), called("what do you think about the venue, Vera?"))
        assertEquals(listOf(leonie), called("so what do you make of it Leonie Whitfield"))
    }

    @Test
    fun `a short message calls everyone it names`() {
        assertEquals(listOf(marianne, leonie), called("Marianne and Leonie!"))
        assertEquals(listOf(vera), called("good night Vera"))
    }

    @Test
    fun `a plain message calls nobody`() {
        assertTrue(called("hey").isEmpty())
        assertTrue(called("what should we cook tonight, any ideas at all").isEmpty())
    }

    @Test
    fun `a name in the middle of a long message is talk about them, not a call`() {
        assertTrue(called("I told my friend that Vera from work would come along later").isEmpty())
    }

    @Test
    fun `a short name must match exactly`() {
        // "Vera" is four letters: "vero" is one off and still calls her; "ver" is too short to guess.
        assertEquals(listOf(vera), called("vero?"))
        assertTrue(called("ver?").isEmpty())
    }

    @Test
    fun `two members equally close call neither`() {
        val anna = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val anne = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
        val two = mapOf(anna to "Anna", anne to "Anne")
        assertTrue(RoomVocative.addressed("Ann?", listOf(anna, anne), two).isEmpty())
        assertEquals(listOf(anna), RoomVocative.addressed("Anna?", listOf(anna, anne), two))
    }

    @Test
    fun `one letter off is one insert, delete or change`() {
        assertTrue(RoomVocative.oneOff("leoni", "leonie"))
        assertTrue(RoomVocative.oneOff("leonie", "leonia"))
        assertTrue(RoomVocative.oneOff("lonie", "leonie"))
        assertFalse(RoomVocative.oneOff("leo", "leonie"))
        assertFalse(RoomVocative.oneOff("leonie", "leonie"))
    }

    private val hale = Uuid.parse("10000000-0000-0000-0000-000000000001")
    private val veraT = Uuid.parse("10000000-0000-0000-0000-000000000002")
    private val ward = Uuid.parse("10000000-0000-0000-0000-000000000003")
    private val sable = Uuid.parse("10000000-0000-0000-0000-000000000004")
    private val cora = Uuid.parse("10000000-0000-0000-0000-000000000005")
    private val scout = Uuid.parse("10000000-0000-0000-0000-000000000006")
    private val board = mapOf(hale to "Hale", veraT to "Vera", ward to "Ward", sable to "Sable", cora to "Cora", scout to "Scout")

    private fun boardCalled(text: String) = RoomVocative.addressed(text, board.keys.toList(), board)

    @Test
    fun `a common word one letter off a name calls nobody`() {
        listOf(
            "I have a question about my budget", "that's very cool", "is it hard?", "put it on the table?",
            "that's the core, right", "don't shout!",
        ).forEach { assertTrue(it, boardCalled(it).isEmpty()) }
        assertEquals(listOf(hale), boardCalled("Hale, what do you think?"))
        assertEquals(listOf(veraT), boardCalled("hey Vera"))
        assertEquals(listOf(cora), boardCalled("thoughts, Cora?"))
    }

    @Test
    fun `more common words at a calling spot call nobody`() {
        listOf("what about the yard?", "we won the award!", "where's the cord?", "is it usable?", "a stout?")
            .forEach { assertTrue(it, boardCalled(it).isEmpty()) }
        // His languages and AI talk at a calling spot: "hele?" (still?) is not Hale, "sora?" is not Cora.
        listOf("hele?", "sora?", "hala?", "vere?", "is it Scott?").forEach { assertTrue(it, boardCalled(it).isEmpty()) }
        listOf("and vice versa", "vice versa?").forEach { assertTrue(it, boardCalled(it).isEmpty()) }
    }

    @Test
    fun `one letter off is a guess only at a calling mark, at the end, or after a hello`() {
        val roster = mapOf(leonie to "Leonie")
        val one = { text: String -> RoomVocative.addressed(text, listOf(leonie), roster) }
        listOf("Leoni?", "hey Leoni", "hey there Leoni how are you", "what do you think, Leoni", "Leoni, are you there")
            .forEach { assertEquals(it, listOf(leonie), one(it)) }
        assertTrue(one("Leoni said that already").isEmpty())
        assertEquals("the exact name still calls her", listOf(leonie), one("Leonie what do you think"))
    }

    @Test
    fun `a short message is no reason to guess a name one letter off`() {
        // His short follow-ups are in his languages and about AI models: "hele yox" is not Hale,
        // "Sora 2" is not Cora, "vere bilersen" is not Vera.
        val roster = mapOf(leonie to "Leonie")
        val one = { text: String -> RoomVocative.addressed(text, listOf(leonie), roster) }
        listOf("Leoni you there", "Leoni pls", "Leoni said that already").forEach { assertTrue(it, one(it).isEmpty()) }
        listOf("hele yox", "hala yok", "Sora 2", "sora vs veo", "vere bilersen", "halt everything", "coca cola", "very cool indeed")
            .forEach { assertTrue(it, boardCalled(it).isEmpty()) }
    }

    @Test
    fun `a name called in his message is the router's to read, and the one it reads answers first`() {
        val input = WaveInput(
            text = "Leoni?",
            members = members,
            hostId = marianne,
            names = names,
            ownerName = "Sam",
        )
        assertTrue("no @: no hard rule, the router reads it", RoomRouter.decides(input))
        assertTrue(RoomInTurn.addressing(input).named.isEmpty())
        val plan = RoomInTurn.plan(input.copy(addressing = RoomAddressing(named = listOf(leonie)))) as RoomTurnPlan.Turns
        assertEquals(RoomWake(leonie, isLast = false, reason = WakeReason.MENTIONED), plan.wakes.first())
        assertTrue("the others may add theirs, or stay quiet", plan.wakes.drop(1).all { it.reason == WakeReason.CHIME })
    }
}
