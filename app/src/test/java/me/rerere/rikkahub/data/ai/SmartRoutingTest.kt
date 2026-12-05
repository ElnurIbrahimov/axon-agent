package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SOTA plan 6.2 - smart routing truth table: classification and the fast-model override
 * decision (pure; fixed inputs, no settings/provider dependencies).
 */
class SmartRoutingTest {

    @Test
    fun `short plain messages are conversational`() {
        assertEquals(TaskKind.CONVERSATIONAL, SmartRouting.classify("hey, how are you?"))
        assertEquals(TaskKind.CONVERSATIONAL, SmartRouting.classify("remind me to call mom"))
        assertEquals(TaskKind.CONVERSATIONAL, SmartRouting.classify("   "))
    }

    @Test
    fun `code markers win over shortness`() {
        assertEquals(TaskKind.CODE, SmartRouting.classify("fix this: ```print(1)```"))
        // explicit code words (lowercased check)
        assertEquals(TaskKind.CODE, SmartRouting.classify("why is my import broken"))
        assertEquals(TaskKind.CODE, SmartRouting.classify("SELECT * FROM users"))
    }

    @Test
    fun `analytical markers and length are deep`() {
        assertEquals(TaskKind.DEEP, SmartRouting.classify("analyze this for me"))
        assertEquals(TaskKind.DEEP, SmartRouting.classify("compare the two options"))
        assertEquals(TaskKind.DEEP, SmartRouting.classify("x".repeat(400)))
        assertEquals(
            TaskKind.DEEP,
            SmartRouting.classify((1..40).joinToString(" ") { "word" }),
        )
    }

    @Test
    fun `route only for conversational turns with a distinct fast model`() {
        val fast = Uuid.random()
        val current = Uuid.random()
        assertEquals(fast, SmartRouting.routeToFastModel("hi there", current, fast))
        assertNull(SmartRouting.routeToFastModel("hi there", fast, fast))
        assertNull(SmartRouting.routeToFastModel("hi there", current, null))
        assertNull(SmartRouting.routeToFastModel("analyze the whole architecture", current, fast))
        assertNull(SmartRouting.routeToFastModel("fix `x` please", current, fast))
    }

    @Test
    fun `a long chat stays on its model even for a short reply`() {
        // E8: the fast model's cache is cold for this history; re-reading it there costs more.
        val fast = Uuid.random()
        val current = Uuid.random()
        assertEquals(fast, SmartRouting.routeToFastModel("thanks!", current, fast, contextChars = 8_000))
        assertNull(SmartRouting.routeToFastModel("thanks!", current, fast, contextChars = 200_000))
    }
}
