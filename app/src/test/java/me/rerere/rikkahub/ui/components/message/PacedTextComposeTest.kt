package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import me.rerere.rikkahub.ui.hooks.LocalMotionHeld
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A2 and the finish-beat contract: a finished reply carries no streaming machinery (no per-frame
 * effects), and [PacedText.revealComplete] turns true only once the stream has ended and every
 * word is on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PacedTextComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a finished reply has no stream effects and is complete at once`() {
        lateinit var paced: PacedText
        compose.setContent { paced = rememberPacedText("A finished reply.", streaming = false) }
        compose.waitForIdle()

        assertEquals("A finished reply.", paced.text)
        assertNull(paced.tail)
        assertNull(paced.fx)
        assertTrue(paced.revealComplete)
    }

    @Test
    fun `a reply still streaming keeps its effects and is not complete`() {
        lateinit var paced: PacedText
        compose.setContent { paced = rememberPacedText("Words that are still being written ", streaming = true) }
        compose.mainClock.advanceTimeBy(100)

        assertNotNull(paced.fx)
        assertFalse(paced.revealComplete)
    }

    @Test
    fun `a reply that finishes is paced out, then complete with its effects gone`() {
        var full by mutableStateOf("")
        var streaming by mutableStateOf(true)
        lateinit var paced: PacedText
        compose.setContent { paced = rememberPacedText(full, streaming) }
        val reply = "word ".repeat(80)

        compose.runOnIdle { full = reply }
        compose.mainClock.advanceTimeBy(50)
        assertTrue("paced, not shown at once: ${paced.text.length}", paced.text.length < reply.length)
        assertFalse(paced.revealComplete)

        compose.runOnIdle { streaming = false }
        compose.waitForIdle()

        assertEquals(reply, paced.text)
        assertTrue(paced.revealComplete)
        assertNull(paced.fx)
    }

    @Test
    fun `a reply typed in starts empty, comes out over its time, and is whole after`() {
        val reply = "word ".repeat(60)
        lateinit var paced: PacedText
        compose.mainClock.autoAdvance = false
        compose.setContent { paced = rememberPacedText(reply, streaming = false, typeInMs = 800) }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("not shown whole: ${paced.text.length}", paced.text.length < reply.length / 4)
        assertFalse(paced.revealComplete)

        compose.mainClock.advanceTimeBy(400)
        assertTrue("about half way: ${paced.text.length}", paced.text.length in reply.length / 4..reply.length * 3 / 4)

        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(reply, paced.text)
        assertTrue(paced.revealComplete)
    }

    @Test
    fun `with motion held or reduced, a reply typed in is whole at once`() {
        val reply = "word ".repeat(60)
        lateinit var paced: PacedText
        compose.setContent {
            CompositionLocalProvider(LocalMotionHeld provides true) {
                paced = rememberPacedText(reply, streaming = false, typeInMs = 800)
            }
        }
        compose.waitForIdle()

        assertEquals(reply, paced.text)
        assertTrue(paced.revealComplete)
        assertNull(paced.fx)
    }
}
