package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.usage.HelperCost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** B5: the pick, standing, split check, minutes and extraction were outside the room's $0.50/day. */
class RoomHelperSpendTest {

    private val day = "2026-11-24"

    @Test
    fun `a helper call adds its price and tokens to today's spend`() {
        val config = RoomConfig(spend = RoomSpend(day = day, usd = 0.10, tokens = 5_000))
        val next = RoomHelperSpend.add(config, day, HelperCost(usd = 0.02, tokens = 1_200))
        assertEquals(0.12, next.spend.usd, 1e-12)
        assertEquals(6_200L, next.spend.tokens)
        assertEquals(0, next.spend.unpricedTurns)
    }

    @Test
    fun `a spend stored for another day starts over`() {
        val config = RoomConfig(spend = RoomSpend(day = "2026-11-23", usd = 0.49, tokens = 90_000, unpricedTurns = 2))
        val next = RoomHelperSpend.add(config, day, HelperCost(usd = 0.01, tokens = 100))
        assertEquals(RoomSpend(day = day, usd = 0.01, tokens = 100), next.spend)
    }

    @Test
    fun `helper calls now reach the daily cap`() {
        // A work room's fifty cents (a chat room's default is double).
        val config = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, usd = 0.47))
        assertFalse(config.overBudget(day))
        val next = RoomHelperSpend.add(config, day, HelperCost(usd = 0.04, tokens = 3_000))
        assertTrue(next.overBudget(day))
    }

    @Test
    fun `a free fast model never switches on the token cap of a priced room`() {
        var config = RoomConfig(spend = RoomSpend(day = day, usd = 0.05))
        repeat(5) { config = RoomHelperSpend.add(config, day, HelperCost(usd = null, tokens = RoomConfig.DAILY_TOKEN_CAP)) }
        assertEquals(0, config.spend.unpricedTurns)
        assertFalse(config.overBudget(day))
        // A room whose members are unpriced already counts tokens: the helpers' tokens count too.
        val unpricedRoom = RoomConfig(spend = RoomSpend(day = day, tokens = RoomConfig.DAILY_TOKEN_CAP - 10, unpricedTurns = 1))
        assertTrue(RoomHelperSpend.add(unpricedRoom, day, HelperCost(usd = null, tokens = 20)).overBudget(day))
    }

    @Test
    fun `only a room's spend changes`() {
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertSame(chat, RoomHelperSpend.apply(chat, day, HelperCost(usd = 0.01, tokens = 10)))
        val room = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), roomMode = RoomMode.MENTION)
        assertEquals(0.01, RoomHelperSpend.apply(room, day, HelperCost(usd = 0.01, tokens = 10)).roomConfig.spend.usd, 1e-12)
    }
}
