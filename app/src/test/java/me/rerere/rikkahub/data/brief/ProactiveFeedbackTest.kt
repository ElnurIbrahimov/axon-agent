package me.rerere.rikkahub.data.brief

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** M5 - five days shown with no answer: ask once; Yes turns the source off, an answer resets the count. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProactiveFeedbackTest {

    private val app = RuntimeEnvironment.getApplication()
    private val source = ProactiveFeedback.FOLLOW_UPS

    @Test
    fun `five ignored days ask, the same day counts once, an answer starts again`() {
        repeat(3) { ProactiveFeedback.shown(app, source, "2026-11-0${it + 1}") }
        ProactiveFeedback.shown(app, source, "2026-11-03")
        assertFalse(ProactiveFeedback.shouldAsk(app, source))
        ProactiveFeedback.answered(app, source)
        repeat(4) { ProactiveFeedback.shown(app, source, "2026-11-1${it}") }
        assertFalse(ProactiveFeedback.shouldAsk(app, source))
        ProactiveFeedback.shown(app, source, "2026-11-14")
        assertTrue(ProactiveFeedback.shouldAsk(app, source))
    }

    @Test
    fun `yes mutes the source, no keeps it and starts the count again`() {
        repeat(5) { ProactiveFeedback.shown(app, ProactiveFeedback.YESTERDAY, "2026-11-2$it") }
        ProactiveFeedback.decide(app, ProactiveFeedback.YESTERDAY, fewer = false)
        assertFalse(ProactiveFeedback.isMuted(app, ProactiveFeedback.YESTERDAY))
        assertFalse(ProactiveFeedback.shouldAsk(app, ProactiveFeedback.YESTERDAY))
        ProactiveFeedback.decide(app, ProactiveFeedback.YESTERDAY, fewer = true)
        assertTrue(ProactiveFeedback.isMuted(app, ProactiveFeedback.YESTERDAY))
        repeat(6) { ProactiveFeedback.shown(app, ProactiveFeedback.YESTERDAY, "2026-12-0$it") }
        assertFalse("a muted source never asks again", ProactiveFeedback.shouldAsk(app, ProactiveFeedback.YESTERDAY))
    }
}
