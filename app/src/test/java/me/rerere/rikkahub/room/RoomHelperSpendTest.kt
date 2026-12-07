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
        assertEquals(0L, next.spend.unpricedTokens)
    }

    @Test
    fun `a spend stored for another day starts over`() {
        val config = RoomConfig(spend = RoomSpend(day = "2026-11-23", usd = 0.49, tokens = 90_000, unpricedTokens = 40_000))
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
    fun `helper calls never touch the unpriced members' allowance`() {
        var config = RoomConfig(spend = RoomSpend(day = day, usd = 0.05))
        repeat(5) { config = RoomHelperSpend.add(config, day, HelperCost(usd = null, tokens = RoomConfig.DAILY_TOKEN_CAP)) }
        assertEquals(0L, config.spend.unpricedTokens)
        assertFalse(config.overBudget(day))
        // Members on unpriced models near their allowance: a helper's tokens do not push them over.
        val unpricedRoom = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, tokens = RoomConfig.DAILY_TOKEN_CAP - 10, unpricedTokens = RoomConfig.DAILY_TOKEN_CAP - 10))
        val next = RoomHelperSpend.add(unpricedRoom, day, HelperCost(usd = null, tokens = 20))
        assertEquals(RoomConfig.DAILY_TOKEN_CAP - 10, next.spend.unpricedTokens)
        assertEquals(RoomConfig.DAILY_TOKEN_CAP + 10, next.spend.tokens)
        assertFalse(next.overBudget(day))
    }

    @Test
    fun `many tokens with only a few unpriced are not over budget`() {
        // One reply from a member with no price used to switch the 400k test on for every turn.
        val config = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, usd = 0.10, tokens = 900_000, unpricedTokens = 3_000))
        assertFalse(config.overBudget(day))
    }

    @Test
    fun `the unpriced members' own tokens reach the allowance`() {
        val config = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, tokens = 400_000, unpricedTokens = 400_000))
        assertTrue(config.overBudget(day))
        assertFalse("399,999 is still under", config.copy(spend = config.spend.copy(unpricedTokens = 399_999)).overBudget(day))
    }

    @Test
    fun `raising the limit raises the allowance and no limit lifts it`() {
        val config = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, tokens = 400_000, unpricedTokens = 400_000))
        // A dollar a day is 800k tokens for the unpriced members.
        assertFalse(config.withCap(1.0).overBudget(day))
        assertTrue(config.withCap(1.0).copy(spend = config.spend.copy(unpricedTokens = 800_000)).overBudget(day))
        assertFalse(config.withCap(0.0).copy(spend = config.spend.copy(unpricedTokens = 5_000_000)).overBudget(day))
    }

    @Test
    fun `a chat room's looser default limit gives a larger allowance`() {
        // A chat room he never set a limit on gets double the work default, so 800k tokens.
        val chat = RoomConfig(spend = RoomSpend(day = day, unpricedTokens = 500_000))
        assertEquals(RoomKind.SOCIAL, chat.kindOf())
        assertFalse(chat.overBudget(day))
        assertTrue(chat.copy(spend = chat.spend.copy(unpricedTokens = 800_000)).overBudget(day))
    }

    @Test
    fun `a room saved with the old unpriced turn count still reads`() {
        val config = RoomConfig.decode("""{"spend":{"day":"$day","usd":0.1,"tokens":500000,"unpricedTurns":1}}""")
        assertEquals(500_000L, config.spend.tokens)
        assertEquals(0L, config.spend.unpricedTokens)
        assertFalse(config.overBudget(day))
    }

    @Test
    fun `only a room's spend changes`() {
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertSame(chat, RoomHelperSpend.apply(chat, day, HelperCost(usd = 0.01, tokens = 10)))
        val room = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), roomMode = RoomMode.MENTION)
        assertEquals(0.01, RoomHelperSpend.apply(room, day, HelperCost(usd = 0.01, tokens = 10)).roomConfig.spend.usd, 1e-12)
    }
}
