package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - the wake table, the caps, and the wrapping-up flag.
 *
 * The cost model lives here: `open_floor` is the only mode that can spend three turns on one
 * user message, and no mode may exceed [RoomScheduler.MAX_WAKES_PER_ROUND].
 */
class RoomSchedulerTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val researcher = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val names = mapOf(host to "Aura", coder to "Coder", writer to "Writer", researcher to "Researcher")
    private val participants = listOf(coder, writer, researcher)

    private fun plan(
        message: String,
        mode: RoomMode,
        alreadySpoken: List<Uuid> = emptyList(),
        roster: List<Uuid> = participants,
        recentSpeakers: List<Uuid> = emptyList(),
    ) = RoomScheduler.plan(
        userMessage = message,
        mode = mode,
        host = host,
        participants = roster,
        names = names,
        alreadySpoken = alreadySpoken,
        recentSpeakers = recentSpeakers,
    )

    @Test
    fun `a one-to-one conversation never gets a round`() {
        assertTrue(plan("hi", RoomMode.NONE).isEmpty())
    }

    @Test
    fun `a room with a single member is a one-to-one chat`() {
        assertTrue(plan("@Aura hi", RoomMode.MENTION, roster = emptyList()).isEmpty())
    }

    @Test
    fun `mention mode wakes only the named members in order`() {
        val wakes = plan("@Writer then @Coder", RoomMode.MENTION)
        assertEquals(listOf(writer, coder), wakes.map { it.member })
        assertEquals(listOf(WakeReason.MENTIONED, WakeReason.MENTIONED), wakes.map { it.reason })
        assertFalse(wakes.first().isLast)
        assertTrue(wakes.last().isLast)
    }

    @Test
    fun `mention mode with no mention falls back to the host`() {
        val wakes = plan("what should we do today", RoomMode.MENTION)
        assertEquals(listOf(host), wakes.map { it.member })
        assertEquals(WakeReason.HOST, wakes.single().reason)
        assertTrue("a single host wake closes the round", wakes.single().isLast)
    }

    @Test
    fun `mention mode never exceeds the three-wake cap`() {
        val wakes = plan("@everyone go", RoomMode.MENTION)
        assertEquals(RoomScheduler.MAX_WAKES_PER_ROUND, wakes.size)
        assertEquals(listOf(host, coder, writer), wakes.map { it.member })
        assertTrue(wakes.last().isLast)
        assertFalse(wakes.dropLast(1).any { it.isLast })
    }

    @Test
    fun `host invites starts with the host and stays open for one invitation`() {
        val wakes = plan("plan the release", RoomMode.HOST_INVITES)
        assertEquals(listOf(host), wakes.map { it.member })
        // Not last: the host may still name a colleague in its reply.
        assertFalse(wakes.single().isLast)
    }

    @Test
    fun `host invites closes the round when the budget is spent`() {
        val wakes = plan(
            "plan the release",
            RoomMode.HOST_INVITES,
            alreadySpoken = listOf(coder, writer),
        )
        assertTrue("no budget left for an invitation", wakes.single().isLast)
    }

    @Test
    fun `open floor wakes every member, capped`() {
        val wakes = plan("anyone", RoomMode.OPEN_FLOOR)
        assertEquals(listOf(host, coder, writer), wakes.map { it.member })
        assertEquals(WakeReason.OPEN_FLOOR, wakes.first().reason)
        assertTrue(wakes.last().isLast)
    }

    /**
     * audit/2026-10-29 room-1 - the cap keeps three wakes, so ORDER decides who never speaks.
     *
     * Before rotation every round started at roster[0] and the same three members answered, which
     * made a six-seat room a three-seat room (the rooms plan promised "every member, capped at 6").
     * Feeding each round's speakers back in as `recentSpeakers` must eventually reach all six.
     */
    @Test
    fun `open floor reaches every member across rounds`() {
        val extra1 = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
        val extra2 = Uuid.parse("ffffffff-0000-0000-0000-000000000006")
        val roster = participants + extra1 + extra2
        val newestFirst = mutableListOf<Uuid>()
        repeat(3) {
            val wakes = plan("anyone", RoomMode.OPEN_FLOOR, roster = roster, recentSpeakers = newestFirst)
            assertTrue("every round must still produce wakes", wakes.isNotEmpty())
            newestFirst.addAll(0, wakes.map { it.member })
        }
        assertEquals(6, newestFirst.distinct().size)
        assertEquals(setOf(host) + roster.toSet(), newestFirst.toSet())
    }

    @Test
    fun `open floor does not always start with the host`() {
        val wakes = plan("anyone", RoomMode.OPEN_FLOOR, recentSpeakers = listOf(host))
        assertEquals(coder, wakes.first().member)
        assertFalse("the member who just spoke must not be wedged back in", host in wakes.map { it.member })
    }

    @Test
    fun `a member who never spoke outranks one who just did`() {
        val wakes = plan(
            "anyone",
            RoomMode.OPEN_FLOOR,
            recentSpeakers = listOf(researcher, writer),
        )
        // host and coder have never spoken, so they come first; the third slot goes to the member
        // whose turn is older.
        assertEquals(listOf(host, coder, writer), wakes.map { it.member })
    }

    @Test
    fun `an already spoken member is never woken twice`() {
        val first = plan("anyone", RoomMode.OPEN_FLOOR)
        val second = plan("anyone", RoomMode.OPEN_FLOOR, alreadySpoken = first.map { it.member })
        assertTrue(second.isEmpty())

        val continued = plan("@Coder @Writer @Researcher", RoomMode.MENTION, alreadySpoken = listOf(coder))
        assertEquals(listOf(writer, researcher), continued.map { it.member })
    }

    @Test
    fun `the host is never woken twice in host invites`() {
        assertTrue(plan("x", RoomMode.HOST_INVITES, alreadySpoken = listOf(host)).isEmpty())
    }

    @Test
    fun `an invitation picks the first new member the host named`() {
        val wake = RoomScheduler.addressedBy(
            speakerReply = "I'll take planning. @Coder can you check the migrations?",
            mode = RoomMode.HOST_INVITES,
            speaker = host,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host),
        )
        assertNotNull(wake)
        assertEquals(coder, wake?.member)
        assertEquals(WakeReason.INVITED, wake?.reason)
        assertTrue("the invited turn closes the round", wake?.isLast == true)
    }

    @Test
    fun `naming itself or an already spoken member is not an invitation`() {
        val selfInvite = RoomScheduler.addressedBy(
            speakerReply = "As @Aura I think we are done",
            mode = RoomMode.HOST_INVITES,
            speaker = host,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host),
        )
        assertNull(selfInvite)

        val repeat = RoomScheduler.addressedBy(
            speakerReply = "@Coder again please",
            mode = RoomMode.HOST_INVITES,
            speaker = host,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host, coder),
        )
        assertNull(repeat)
    }

    @Test
    fun `an invitation is refused once the round budget is spent`() {
        val wake = RoomScheduler.addressedBy(
            speakerReply = "@Researcher look",
            mode = RoomMode.HOST_INVITES,
            speaker = host,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host, coder, writer),
        )
        assertNull(wake)
    }

    @Test
    fun `the roster puts the host first and drops duplicates`() {
        assertEquals(
            listOf(host, coder, writer),
            RoomScheduler.members(host, listOf(coder, writer, coder, host)),
        )
    }

    @Test
    fun `a headless sender never gets a round`() {
        // cron / telegram / browser / sub-agent / workflow keep driving the host only:
        // one turn, never a fan-out to the whole roster.
        assertFalse(RoomScheduler.shouldRun(RoomMode.OPEN_FLOOR, isHeadless = true, memberCount = 4))
        assertTrue(RoomScheduler.shouldRun(RoomMode.OPEN_FLOOR, isHeadless = false, memberCount = 4))
        assertFalse(RoomScheduler.shouldRun(RoomMode.NONE, isHeadless = false, memberCount = 4))
        assertFalse(RoomScheduler.shouldRun(RoomMode.MENTION, isHeadless = false, memberCount = 1))
    }

    @Test
    fun `a pass is judged from what the wake produced`() {
        assertTrue(RoomPass.isPass(emptyList()))
        assertTrue(RoomPass.isPass(listOf(reply(""))))
        // audit/2026-10-29 3.1 - the documented token, not an English word.
        assertTrue(RoomPass.isPass(listOf(reply(RoomPass.SILENT_SENTINEL))))
        assertTrue(RoomPass.isPass(listOf(reply("**<silent/>**"))))
        // A bare uppercase PASS is silence anywhere; "Pass." only where PASS was offered.
        assertTrue(RoomPass.isPass(listOf(reply("PASS"))))
        assertFalse(RoomPass.isPass(listOf(reply("Pass."))))
        assertTrue(RoomPass.isPass(listOf(reply("Pass.")), passOffered = true))
        assertFalse(RoomPass.isPass(listOf(reply("Here is the fix."))))
        assertFalse(
            "a turn that ran a tool did work even when it says nothing",
            RoomPass.isPass(
                listOf(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "web_search", input = "{}")),
                    )
                )
            ),
        )
    }

    @Test
    fun `a pass marker is attributable, empty, and projected only as a short note`() {
        val marker = RoomPass.marker(writer)
        assertTrue(RoomPass.isMarker(marker))
        assertEquals(writer, marker.speakerId)
        assertTrue(marker.parts.isEmpty())
        assertEquals(RoomPass.STOP_REASON, marker.stopReason)

        val projected = RoomProjection.project(
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("go"))),
                marker,
                reply("my turn", speaker = coder),
            ),
            selfId = coder,
            hostId = host,
            names = names,
        )
        // N2 (D5): the others know the writer was there and passed; the marker itself never goes out.
        assertEquals(3, projected.size)
        assertEquals("<msg from=\"User\">\ngo\n</msg>\n", projected[0].toText())
        assertEquals("(Writer passed)\n", projected[1].toText())
        assertTrue(projected.none { RoomPass.isDropped(it) })
        assertEquals("my turn", projected[2].toText())
    }

    private fun reply(text: String, speaker: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
    )
    @Test
    fun `a deleted assistant is pruned from the roster on the next round`() {
        val ghost = Uuid.parse("99999999-0000-0000-0000-000000000009")
        // A deleted assistant stays in participants forever: no name, no model, so it can never
        // be woken, yet the settings sheet kept listing it as a member of the room.
        assertEquals(
            listOf(writer),
            RoomScheduler.pruneMembers(
                host = host,
                participants = listOf(writer, ghost),
                names = mapOf(host to "Aura", writer to "Writer"),
            ),
        )
        // The host is not a participant even if it was saved as one.
        assertEquals(
            listOf(writer),
            RoomScheduler.pruneMembers(host, listOf(host, writer), mapOf(host to "Aura", writer to "Writer")),
        )
    }

    @Test
    fun `a regenerated turn reuses the cue its first run had`() {
        // audit/2026-10-29 3.5 - regenerating without the wake re-runs the member under
        // different instructions, so the second answer is not the first answer retried.
        assertEquals(
            WakeReason.HOST,
            RoomWake.forRegenerate(host, host, RoomMode.MENTION, previousSpeaker = writer).reason,
        )
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host).reason,
        )
        // A derived role that may PASS (a take-turns hand-off, the open floor) comes back as a
        // named turn: the regenerate path never reads a PASS, so its cue could post a literal one.
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host).reason,
        )
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null).reason,
        )
        RoomMode.entries.filter { it.isRoom }.forEach { mode ->
            listOf(host, null).forEach { previous ->
                assertFalse("$mode after $previous", RoomWake.forRegenerate(writer, host, mode, previousSpeaker = previous).reason.offersPass)
            }
        }
        assertFalse(
            "a regenerate is not the round's last wake; brevity would change the answer",
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host).isLast,
        )
    }

    @Test
    fun `a regenerated turn keeps the reason its message recorded`() {
        // B1: regenerating a member he named (or replied to) in a host-invites or open-floor room
        // used to come back as a capped, folded hand-off.
        val named = RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host, recorded = "named")
        assertEquals(WakeReason.MENTIONED, named.reason)
        assertEquals(RoomReplyLength.FULL, RoomReplyLength.of(named.reason))
        assertEquals(
            WakeReason.REPLY,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null, recorded = "reply").reason,
        )
        assertEquals(
            WakeReason.WHISPER,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "whisper").reason,
        )
        assertEquals(
            WakeReason.HOST,
            RoomWake.forRegenerate(host, host, RoomMode.OPEN_FLOOR, previousSpeaker = writer, recorded = "host").reason,
        )
        // A role that may PASS is not replayed: the regenerate path never reads a PASS or a REACT, so
        // a chime-in's cue could post a literal "REACT 👍" or "PASS". It is derived as before.
        assertEquals(
            "a chime-in comes back as a named turn",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "chime").reason,
        )
        listOf("chime", "react", "wave", "open_floor", "handoff", "standup", "continued").forEach { recorded ->
            val wake = RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = recorded)
            assertEquals(recorded, WakeReason.MENTIONED, wake.reason)
            assertFalse(recorded, wake.reason.offersPass)
        }
        assertEquals(
            "none recorded (an older message): derived, never a role that may pass",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host, recorded = null).reason,
        )
        assertEquals(
            "not a wake: derived, never a role that may pass",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null, recorded = "duplicate").reason,
        )
        assertFalse(RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "named").isLast)
    }

    /**
     * audit/2026-10-29 room-2 - a peer hands a point to a peer.
     *
     * Before this the only address the scheduler acted on was the host's, in one mode. Two members
     * could name each other all day and the room would never pass the point on.
     */
    @Test
    fun `a member may address a peer in any mode`() {
        val wake = RoomScheduler.addressedBy(
            speakerReply = "@Researcher take the schema question",
            mode = RoomMode.OPEN_FLOOR,
            speaker = coder,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host, coder),
        )
        assertNotNull(wake)
        assertEquals(researcher, wake?.member)
        assertEquals(WakeReason.ADDRESSED, wake?.reason)
        assertEquals(coder, wake?.addressedBy)
    }

    @Test
    fun `only the address that spends the last slot carries the closing cue`() {
        val withRoomLeft = RoomScheduler.addressedBy(
            speakerReply = "@Researcher have a look",
            mode = RoomMode.MENTION,
            speaker = coder,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host),
        )
        assertNotNull(withRoomLeft)
        assertFalse("two slots were still in hand", withRoomLeft!!.isLast)

        val lastSlot = RoomScheduler.addressedBy(
            speakerReply = "@Researcher have a look",
            mode = RoomMode.MENTION,
            speaker = coder,
            host = host,
            participants = participants,
            names = names,
            alreadySpoken = listOf(host, writer),
        )
        assertNotNull(lastSlot)
        assertTrue("this wake is the round's third and last", lastSlot!!.isLast)
    }

    @Test
    fun `no address is possible once the budget is spent`() {
        assertNull(
            RoomScheduler.addressedBy(
                speakerReply = "@Researcher now",
                mode = RoomMode.OPEN_FLOOR,
                speaker = coder,
                host = host,
                participants = participants,
                names = names,
                alreadySpoken = listOf(host, coder, writer),
            )
        )
    }
    // ---- audit/2026-10-29 room-6: panel ----

    @Test
    fun `a panel asks every member in isolation and the host closes it`() {
        val host = Uuid.parse("00000000-0000-0000-0000-0000000000aa")
        val a = Uuid.parse("00000000-0000-0000-0000-0000000000bb")
        val b = Uuid.parse("00000000-0000-0000-0000-0000000000cc")
        val wakes = RoomScheduler.plan(
            mode = RoomMode.PANEL,
            host = host,
            participants = listOf(a, b),
            userMessage = "which database should I pick?",
            names = mapOf(host to "Host", a to "A", b to "B"),
            recentSpeakers = emptyList(),
        )
        assertEquals(
            "stances first, host last: a synthesis before the stances would anchor them",
            listOf(a, b, host),
            wakes.map { it.member },
        )
        assertEquals(WakeReason.PANEL_STANCE, wakes.first().reason)
        assertEquals(WakeReason.PANEL_SYNTHESIS, wakes.last().reason)
        assertTrue("the host's synthesis closes the round", wakes.last().isLast)
    }

    @Test
    fun `a panel reserves one wake for the synthesis`() {
        val host = Uuid.parse("00000000-0000-0000-0000-0000000000aa")
        val others = (1..5).map { Uuid.parse("00000000-0000-0000-0000-00000000000$it") }
        val wakes = RoomScheduler.plan(
            mode = RoomMode.PANEL,
            host = host,
            participants = others,
            userMessage = "q",
            names = (listOf(host) + others).associateWith { "M" },
            recentSpeakers = emptyList(),
        )
        assertEquals(RoomScheduler.MAX_WAKES_PER_ROUND, wakes.size)
        assertEquals(
            "the summary must never be truncated away by too many stances",
            WakeReason.PANEL_SYNTHESIS,
            wakes.last().reason,
        )
        assertTrue(wakes.dropLast(1).all { it.reason == WakeReason.PANEL_STANCE })
    }

    @Test
    fun `a panel never wakes the same member twice`() {
        val host = Uuid.parse("00000000-0000-0000-0000-0000000000aa")
        val a = Uuid.parse("00000000-0000-0000-0000-0000000000bb")
        val wakes = RoomScheduler.plan(
            mode = RoomMode.PANEL,
            host = host,
            participants = listOf(a),
            userMessage = "q",
            names = mapOf(host to "Host", a to "A"),
            recentSpeakers = emptyList(),
        )
        assertEquals(wakes.size, wakes.map { it.member }.distinct().size)
    }

}
