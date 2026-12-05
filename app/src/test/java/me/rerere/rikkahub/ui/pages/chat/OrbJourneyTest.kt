package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.ui.geometry.Rect
import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The empty chat: the orb's journey from the greeting to the working slot, and the starters under it. */
class OrbJourneyTest {

    @Test
    fun `only the greeting leaving, with the journey on and its orb placed, arms a flight`() {
        assertTrue(orbJourneyArmed(wasGreeting = true, greeting = false, enabled = true, heroPlaced = true))
        assertFalse(orbJourneyArmed(wasGreeting = false, greeting = false, enabled = true, heroPlaced = true))
        assertFalse(orbJourneyArmed(wasGreeting = true, greeting = true, enabled = true, heroPlaced = true))
        // Reduced motion, a room, or Material's indicator: no journey.
        assertFalse(orbJourneyArmed(wasGreeting = true, greeting = false, enabled = false, heroPlaced = true))
        assertFalse(orbJourneyArmed(wasGreeting = true, greeting = false, enabled = true, heroPlaced = false))
    }

    @Test
    fun `the flight starts at the greeting, ends in the slot, and shrinks on the way`() {
        val hero = Rect(100f, 800f, 144f, 844f)
        val slot = Rect(16f, 300f, 44f, 328f)
        assertNear(hero, orbFlightRect(hero, slot, 0f))
        assertNear(slot, orbFlightRect(hero, slot, 1f))
        val mid = orbFlightRect(hero, slot, 0.5f)
        assertTrue(mid.width < hero.width && mid.width > slot.width)
        assertTrue(mid.top < hero.top && mid.top > slot.top)
        // Out-of-range progress is held at the ends.
        assertNear(slot, orbFlightRect(hero, slot, 1.4f))
        assertNear(hero, orbFlightRect(hero, slot, -0.3f))
    }

    private fun assertNear(expected: Rect, actual: Rect) {
        assertEquals(expected.left, actual.left, 0.01f)
        assertEquals(expected.top, actual.top, 0.01f)
        assertEquals(expected.right, actual.right, 0.01f)
        assertEquals(expected.bottom, actual.bottom, 0.01f)
    }

    @Test
    fun `the dissolve fades as it shrinks`() {
        val (startAlpha, startScale) = orbDissolve(0f)
        assertEquals(1f, startAlpha, 0f)
        assertEquals(1f, startScale, 1e-4f)
        val (alpha, scale) = orbDissolve(1f)
        assertEquals(0f, alpha, 0f)
        assertEquals(0.55f, scale, 1e-4f)
    }

    @Test
    fun `his idea leads the starters in the place of the most generic one`() {
        val generic = listOf("What can you do?", "Summarize a page", "Plan my day")
        assertEquals(listOf("idea", "Summarize a page", "Plan my day"), emptyChatStarters("idea", generic, room = 3))
        assertEquals(generic, emptyChatStarters(null, generic, room = 3))
        // Live rows (waiting, due, running) take room first.
        assertEquals(listOf("idea"), emptyChatStarters("idea", generic, room = 1))
        assertTrue(emptyChatStarters("idea", generic, room = 0).isEmpty())
        assertTrue(emptyChatStarters("idea", generic, room = -1).isEmpty())
    }

    @Test
    fun `the idea starter changes each day among his newest ideas`() {
        val ideas = listOf("one", "two  ideas\nhere", "three", "four", "five", "six")
        assertEquals("one", pickIdeaStarter(ideas, epochDay = 0))
        assertEquals("two ideas here", pickIdeaStarter(ideas, epochDay = 1))
        // Only the newest five are in the rotation.
        assertEquals("one", pickIdeaStarter(ideas, epochDay = 5))
        assertNull(pickIdeaStarter(emptyList(), epochDay = 3))
        assertNull(pickIdeaStarter(listOf("  "), epochDay = 3))
    }

    @Test
    fun `each message is told the model of the reply before it`() {
        val deepseek = Uuid.random()
        val opus = Uuid.random()
        val chat = listOf(
            MessageRole.USER to null,
            MessageRole.ASSISTANT to deepseek,
            MessageRole.USER to null,
            MessageRole.ASSISTANT to opus,
            MessageRole.ASSISTANT to opus,
        )
        assertEquals(listOf(null, null, deepseek, deepseek, opus), previousReplyModels(chat))
    }
}
