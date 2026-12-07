package me.rerere.rikkahub.room

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The room's router: one quick call reads whom an owner message is for when no hard rule says it.
 * Its answer as it is read, its fallback when the call fails or is too slow (everyone may answer),
 * and the hard rules that never make the call.
 */
class RoomRouterTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val members = listOf(marianne, leonie, vera)
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie Whitfield", vera to "Vera")

    private fun input(text: String) = WaveInput(
        text = text,
        members = members,
        hostId = marianne,
        names = names,
        ownerName = "Sam",
    )

    private fun parse(raw: String) = RoomRouter.parse(raw, members, names)

    // ---- reading the answer ----

    @Test
    fun `the members it names are the ones the message is for, in its order`() {
        assertEquals(RoomAddressing(named = listOf(leonie)), parse("""{"to": ["Leonie Whitfield"], "everyone": false, "greeting": false}"""))
        assertEquals(RoomAddressing(named = listOf(vera, leonie)), parse("""{"to": ["Vera", "Leonie Whitfield"]}"""))
        assertEquals("nobody in particular", RoomAddressing(), parse("""{"to": [], "everyone": false, "greeting": false}"""))
    }

    @Test
    fun `fences, text around it, any case, an @, a first name, one name alone or an id are read`() {
        assertEquals(
            RoomAddressing(named = listOf(leonie, vera)),
            parse("Sure.\n```json\n{\"to\": [\"leonie whitfield\", \"@Vera\"]}\n```\nHope that helps."),
        )
        assertEquals("a first name no one else has", RoomAddressing(named = listOf(leonie)), parse("""{"to": ["Leonie"]}"""))
        assertEquals("one name instead of a list", RoomAddressing(named = listOf(vera)), parse("""{"to": "Vera"}"""))
        assertEquals(RoomAddressing(named = listOf(marianne)), parse("""{"to": ["$marianne"]}"""))
    }

    @Test
    fun `names outside the room are left out, and each member counts once`() {
        assertEquals(RoomAddressing(named = listOf(vera)), parse("""{"to": ["Sam", "Ghost", "Vera", "vera", "@VERA"]}"""))
        val anna = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val annaLee = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
        val two = mapOf(anna to "Anna Smith", annaLee to "Anna Lee")
        assertEquals("a first name two members share is nobody", RoomAddressing(), RoomRouter.parse("""{"to": ["Anna"]}""", listOf(anna, annaLee), two))
    }

    @Test
    fun `everyone and a greeting are read as flags`() {
        assertEquals(RoomAddressing(everyone = true, greeting = true), parse("""{"to": [], "everyone": true, "greeting": true}"""))
        assertEquals(RoomAddressing(greeting = true), parse("""{"greeting": "True"}"""))
        assertEquals(RoomAddressing(), parse("""{"to": null, "everyone": "no", "greeting": false}"""))
    }

    @Test
    fun `an answer it cannot read decides nothing`() {
        listOf(
            "Leonie, I think.", "", "{not json at all", """{"answer": ["Vera"]}""", """["Vera"]""", "{}",
        ).forEach { assertNull(it, parse(it)) }
    }

    // ---- the call ----

    @Test
    fun `one call reads his message with the lines before it and the members`() = runTest {
        var asked = ""
        val quiet = input("haha really?").copy(voiceOf = { if (it == vera) RoomVoice.NAMED_ONLY else RoomVoice.NORMAL })
        val routed = RoomRouter.route(
            quiet,
            recent = listOf("Sam" to "how was the concert?", "Leonie Whitfield" to "Loud. I lost my voice."),
            roles = mapOf(leonie to "music and travel"),
        ) { prompt ->
            asked = prompt
            """{"to": ["Leonie Whitfield"], "everyone": false, "greeting": false}"""
        }
        assertEquals(RoomRouting(RoomAddressing(named = listOf(leonie))), routed)
        assertTrue(asked, asked.startsWith(RoomRouter.PROMPT_HEAD))
        assertTrue(asked, asked.contains("haha really?"))
        assertTrue(asked, asked.contains("Leonie Whitfield: Loud. I lost my voice."))
        assertTrue(asked, asked.contains("- Leonie Whitfield: music and travel"))
        assertTrue(asked, asked.contains("- Vera (speaks only when named)"))
        assertTrue(asked, asked.contains("New message from Sam"))
    }

    @Test
    fun `a call slower than its limit lets everyone answer`() = runTest {
        var calls = 0
        val routed = RoomRouter.route(input("where should we eat?")) {
            calls++
            delay(RoomRouter.TIMEOUT_MS * 3)
            """{"to": ["Vera"]}"""
        }
        assertEquals(1, calls)
        assertEquals(RoomRouting(RoomRouter.EVERYONE_MAY_ANSWER, fellBack = true), routed)
        assertEquals(4_000L, RoomRouter.TIMEOUT_MS)
        assertEquals(RoomRouter.TIMEOUT_MS, RoomRouter.LIMITS.fastTimeoutMs)
        assertEquals(RoomRouter.TIMEOUT_MS, RoomRouter.LIMITS.ownTimeoutMs)
        assertEquals(RoomRouter.TIMEOUT_MS, RoomRouter.LIMITS.thinkingTimeoutMs)
    }

    @Test
    fun `a failed call lets everyone answer, and says why`() = runTest {
        val broken = java.io.IOException("connection reset")
        val routed = RoomRouter.route(input("where should we eat?")) { throw broken }
        assertEquals(RoomRouter.EVERYONE_MAY_ANSWER, routed?.addressing)
        assertTrue(routed!!.fellBack)
        // Coroutines may hand back a copy of the exception (stack trace recovery): same kind, same text.
        assertEquals(broken::class, routed.failure!!::class)
        assertEquals(broken.message, routed.failure!!.message)
    }

    @Test
    fun `an unreadable or empty answer lets everyone answer`() = runTest {
        val unreadable = RoomRouter.route(input("where should we eat?")) { "I'd say Leonie." }
        assertEquals(RoomRouting(RoomRouter.EVERYONE_MAY_ANSWER, fellBack = true), unreadable)
        val none = RoomRouter.route(input("where should we eat?")) { null }
        assertEquals(RoomRouting(RoomRouter.EVERYONE_MAY_ANSWER, fellBack = true), none)
    }

    @Test
    fun `everyone may answer - each still decides, and nobody is pushed to speak`() {
        val turns = (RoomInTurn.plan(input("where should we eat?").copy(addressing = RoomRouter.EVERYONE_MAY_ANSWER)) as RoomTurnPlan.Turns).wakes
        assertEquals(members, turns.map { it.member })
        assertEquals(WakeReason.HOST, turns.first().reason)
        assertTrue("the host may leave it to the others", turns.first().passOffered)
        assertTrue(turns.drop(1).all { it.reason == WakeReason.CHIME && it.passOffered })
    }

    // ---- the hard rules ----

    @Test
    fun `a hard rule decides and no call is made`() = runTest {
        var calls = 0
        val hard = listOf(
            "an @name" to input("@Vera where should we eat?"),
            "@everyone" to input("@everyone where should we eat?"),
            "a swipe reply" to input("why that one?").copy(replyTo = vera),
            "a whisper" to input("is she upset?").copy(whisperTo = leonie),
            "Hear X out" to input("Hear Vera out").copy(hearOut = vera),
            "today's budget" to input("where should we eat?").copy(capReached = true),
            "a vote" to input("Decide: Gabala or Sheki?"),
            "a plain thanks" to input("thanks Leoni!"),
            "a picture alone" to input("").copy(hasAttachments = true),
            "a room of one" to input("where should we eat?").copy(members = listOf(marianne)),
        )
        hard.forEach { (what, message) ->
            assertFalse(what, RoomRouter.decides(message))
            val routed = RoomRouter.route(message) {
                calls++
                """{"to": ["Leonie"]}"""
            }
            assertNull(what, routed)
        }
        assertEquals("no call for a hard rule", 0, calls)
    }

    @Test
    fun `an @name or a swipe reply goes only to that member, the others stay out`() {
        val named = RoomInTurn.plan(input("@Vera where should we eat?")) as RoomTurnPlan.Turns
        assertEquals(listOf(vera), named.wakes.map { it.member })
        val replied = RoomInTurn.plan(input("why that one?").copy(replyTo = vera)) as RoomTurnPlan.Turns
        assertEquals(listOf(vera), replied.wakes.map { it.member })
    }

    @Test
    fun `a message with no hard rule is the router's to read`() {
        listOf("Leoni?", "haha really?", "hey", "good night everyone", "what do you all think?", "ok and then?").forEach {
            assertTrue(it, RoomRouter.decides(input(it)))
            assertFalse(it, RoomRouter.hardRule(input(it)))
        }
    }
}
