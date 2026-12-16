package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.repository.decodeRoomMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A room saved by an earlier build opens exactly as it was saved. The room's settings are one JSON
 * column, and one value this build cannot read makes [RoomConfig.decode] fall back to the defaults:
 * the voices, the per-member models, the daily limit, the purpose and a running team task would all
 * be gone. So every field and every stored enum name is read here from the text an older build
 * wrote, through the room's own Json, and written back unchanged.
 */
class RoomConfigLegacyDecodeTest {

    private val leonie = "11111111-0000-0000-0000-000000000001"
    private val rex = "22222222-0000-0000-0000-000000000002"
    private val vera = "33333333-0000-0000-0000-000000000003"
    private val juno = "44444444-0000-0000-0000-000000000004"
    private val flash = "55555555-0000-0000-0000-000000000005"
    private val parentRoom = "66666666-0000-0000-0000-000000000006"
    private val takenFrom = "77777777-0000-0000-0000-000000000007"

    /** Every setting a room can hold, as a stored row has it (with a key this build does not know). */
    private val stored = """
        {
          "voices": {"$leonie": "named", "$rex": "quiet", "$vera": "normal", "$juno": "chatty"},
          "models": {"$rex": "$flash"},
          "dailyCapUsd": 1.25,
          "agentTalk": false,
          "purpose": "Lisbon trip",
          "parallel": false,
          "leadFirst": false,
          "smartPick": false,
          "reactRound": true,
          "spend": {"day": "2026-11-25", "usd": 0.31, "tokens": 120000, "unpricedTokens": 4000, "unpricedTurns": 2},
          "lastRound": {
            "anchorId": "m1",
            "outcomes": [
              {"member": "$rex", "outcome": "spoke"},
              {"member": "$vera", "outcome": "passed", "gist": "the museum is closed on Mondays"}
            ],
            "hops": 2,
            "costUsd": 0.02,
            "endedAtMs": 1764064800000,
            "workedMs": 41000,
            "receipts": [{"member": "$rex", "ms": 12000, "costUsd": 0.01}, {"member": "$vera", "ms": 3000}],
            "stopped": true
          },
          "teamTask": {
            "id": "task-1",
            "goal": "Book the trip",
            "lead": "$leonie",
            "phase": "ASK_OWNER",
            "turnsUsed": 3,
            "turnCap": 10,
            "replansLeft": 0,
            "reviewed": true,
            "stalls": 1,
            "resumeTo": "RUNNING",
            "question": "Which dates?",
            "items": {
              "row-1": {
                "assignee": "$rex",
                "kind": "act",
                "goal": "Book the flights",
                "doneWhen": "a booking code",
                "evidence": ["call-1"],
                "proofTools": ["web_search"]
              }
            },
            "reviewNotes": "Check the baggage",
            "answerId": "m9",
            "startedAtMs": 1764060000000,
            "chatOrTask": "m7"
          },
          "minutes": {"day": "2026-11-25", "text": "Decided: Baixa.", "atMs": 1764070000000},
          "standing": {"agreed": "Baixa", "disputed": "the budget", "open": "the dates, from Sam", "anchorId": "m1"},
          "standupHour": 8,
          "lastStandupDay": "2026-11-24",
          "asideOf": "$parentRoom",
          "asideFrom": "$takenFrom",
          "reasoning": "LOW",
          "kind": "work",
          "capChosen": true,
          "aSettingFromALaterBuild": {"on": true}
        }
    """.trimIndent()

    private val expected = RoomConfig(
        voices = mapOf(
            leonie to RoomVoice.NAMED_ONLY,
            rex to RoomVoice.QUIET,
            vera to RoomVoice.NORMAL,
            juno to RoomVoice.CHATTY,
        ),
        models = mapOf(rex to flash),
        dailyCapUsd = 1.25,
        agentTalk = false,
        purpose = "Lisbon trip",
        parallel = false,
        leadFirst = false,
        smartPick = false,
        reactRound = true,
        spend = RoomSpend(day = "2026-11-25", usd = 0.31, tokens = 120_000, unpricedTokens = 4_000),
        lastRound = RoomRoundRecord(
            anchorId = "m1",
            outcomes = listOf(
                RoomMemberOutcome(rex, "spoke"),
                RoomMemberOutcome(vera, "passed", gist = "the museum is closed on Mondays"),
            ),
            hops = 2,
            costUsd = 0.02,
            endedAtMs = 1_764_064_800_000,
            workedMs = 41_000,
            receipts = listOf(RoomMemberReceipt(rex, ms = 12_000, costUsd = 0.01), RoomMemberReceipt(vera, ms = 3_000)),
            stopped = true,
        ),
        teamTask = TeamTaskState(
            id = "task-1",
            goal = "Book the trip",
            lead = leonie,
            phase = TeamPhase.ASK_OWNER,
            turnsUsed = 3,
            turnCap = 10,
            replansLeft = 0,
            reviewed = true,
            stalls = 1,
            resumeTo = TeamPhase.RUNNING,
            question = "Which dates?",
            items = mapOf(
                "row-1" to TeamItem(
                    assignee = rex,
                    kind = TeamItem.KIND_ACT,
                    goal = "Book the flights",
                    doneWhen = "a booking code",
                    evidence = listOf("call-1"),
                    proofTools = listOf("web_search"),
                ),
            ),
            reviewNotes = "Check the baggage",
            answerId = "m9",
            startedAtMs = 1_764_060_000_000,
            chatOrTask = "m7",
        ),
        minutes = RoomMinutes(day = "2026-11-25", text = "Decided: Baixa.", atMs = 1_764_070_000_000),
        standing = RoomStanding(agreed = "Baixa", disputed = "the budget", open = "the dates, from Sam", anchorId = "m1"),
        standupHour = 8,
        lastStandupDay = "2026-11-24",
        asideOf = Uuid.parse(parentRoom),
        asideFrom = Uuid.parse(takenFrom),
        reasoning = "LOW",
        kind = RoomKind.WORK,
        capChosen = true,
    )

    @Test
    fun `a room saved by an earlier build reads back every setting it held`() {
        val decoded = RoomConfig.decode(stored)

        assertEquals(expected, decoded)
        // What the settings mean once read, so nothing fell back to a default on the way.
        assertEquals(RoomVoice.NAMED_ONLY, decoded.voiceOf(Uuid.parse(leonie)))
        assertEquals(Uuid.parse(flash), decoded.modelOf(Uuid.parse(rex)))
        assertEquals(1.25, decoded.capUsd!!, 0.0)
        assertFalse("the older take-turns switch reads back as stored", decoded.parallel)
        assertEquals(RoomKind.WORK, decoded.kindOf())
        assertEquals(ReasoningLevel.LOW, decoded.reasoningLevel)
        assertTrue("its team task is still running", decoded.teamTask!!.active)
    }

    @Test
    fun `writing it back keeps every stored name, so the next read is the same room`() {
        val decoded = RoomConfig.decode(stored)
        val written = RoomConfig.encode(decoded)

        assertEquals(decoded, RoomConfig.decode(written))
        listOf("\"named\"", "\"quiet\"", "\"normal\"", "\"chatty\"", "\"work\"", "\"ASK_OWNER\"", "\"RUNNING\"", "\"LOW\"").forEach { name ->
            assertTrue("$name is written as it was stored: $written", written.contains(name))
        }
    }

    @Test
    fun `every voice name a room ever stored reads as its voice`() {
        val names = mapOf(
            "named" to RoomVoice.NAMED_ONLY,
            "quiet" to RoomVoice.QUIET,
            "normal" to RoomVoice.NORMAL,
            "chatty" to RoomVoice.CHATTY,
        )
        names.forEach { (name, voice) ->
            val config = RoomConfig.decode("""{"voices": {"$rex": "$name"}, "purpose": "kept"}""")
            assertEquals(name, voice, config.voiceOf(Uuid.parse(rex)))
            assertEquals("the rest of the room is kept with it", "kept", config.purpose)
        }
    }

    @Test
    fun `both room kinds read back by their stored names`() {
        assertEquals(RoomKind.SOCIAL, RoomConfig.decode("""{"kind": "social", "purpose": "plan the launch"}""").kindOf())
        assertEquals(RoomKind.WORK, RoomConfig.decode("""{"kind": "work", "purpose": "Night owls"}""").kindOf())
    }

    @Test
    fun `every team task phase a room ever stored reads as its phase`() {
        val names = mapOf(
            "PLANNING" to TeamPhase.PLANNING,
            "RUNNING" to TeamPhase.RUNNING,
            "CHECK" to TeamPhase.CHECK,
            "REVIEW" to TeamPhase.REVIEW,
            "FINAL" to TeamPhase.FINAL,
            "ASK_OWNER" to TeamPhase.ASK_OWNER,
            "DONE" to TeamPhase.DONE,
            "CANCELLED" to TeamPhase.CANCELLED,
        )
        names.forEach { (name, phase) ->
            val config = RoomConfig.decode(
                """{"teamTask": {"id": "t", "goal": "Book it", "lead": "$leonie", "phase": "$name", "resumeTo": "$name"}, "dailyCapUsd": 2.0}""",
            )
            assertEquals(name, phase, config.teamTask?.phase)
            assertEquals(name, phase, config.teamTask?.resumeTo)
            assertEquals("the rest of the room is kept with it", 2.0, config.dailyCapUsd, 0.0)
        }
    }

    @Test
    fun `a crew chat keeps each member's model and voice through a write`() {
        // B7a keeps the per-chat "Model in this room" map: crew members are keyed like any member.
        val member = "88888888-0000-0000-0000-000000000008"
        val config = RoomConfig.decode(stored).let {
            it.copy(models = it.models + (member to flash), voices = it.voices + (member to RoomVoice.QUIET))
        }

        val reread = RoomConfig.decode(RoomConfig.encode(config))

        assertEquals(Uuid.parse(flash), reread.modelOf(Uuid.parse(member)))
        assertEquals(Uuid.parse(flash), reread.modelOf(Uuid.parse(rex)))
        assertEquals(RoomVoice.QUIET, reread.voiceOf(Uuid.parse(member)))
        assertEquals(config.models, reread.models)
        assertEquals(config.voices, reread.voices)
    }

    @Test
    fun `B7 - a team task stored before helpers decodes fully attended, and a helper item keeps its run`() {
        // The stored task above has no "helpers" and its item no "runId": it stays as it was planned,
        // every item an attended turn (a helper is only for tasks begun since).
        val old = RoomConfig.decode(stored).teamTask!!
        assertFalse(old.helpers)
        assertEquals(null, old.items.getValue("row-1").runId)
        assertEquals(TeamItem.KIND_ACT, old.items.getValue("row-1").kind)
        // A task begun now writes both, and they read back.
        val now = old.copy(helpers = true, items = old.items.mapValues { (_, item) -> item.copy(runId = "run-7") })
        val reread = RoomConfig.decode(RoomConfig.encode(RoomConfig(teamTask = now))).teamTask!!
        assertTrue(reread.helpers)
        assertEquals("run-7", reread.items.getValue("row-1").runId)
    }

    @Test
    fun `every room mode a conversation ever stored reads as its mode`() {
        assertEquals(RoomMode.NONE, decodeRoomMode(""))
        assertEquals(RoomMode.MENTION, decodeRoomMode("mention"))
        assertEquals(RoomMode.HOST_INVITES, decodeRoomMode("host_invites"))
        assertEquals(RoomMode.OPEN_FLOOR, decodeRoomMode("open_floor"))
        assertEquals(RoomMode.PANEL, decodeRoomMode("panel"))
    }
}
