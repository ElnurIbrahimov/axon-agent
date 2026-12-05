package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import android.provider.Settings
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import me.rerere.rikkahub.ui.hooks.isReducedMotion
import me.rerere.rikkahub.ui.modifier.PRESSED_SCALE
import me.rerere.rikkahub.ui.modifier.pressScaleFor
import me.rerere.rikkahub.ui.modifier.pressedScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Each action speaks its own light haptic, and a press never moves with animations off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppHapticsTest {

    private class Recorder : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            types += hapticFeedbackType
        }
    }

    @Test
    fun `send and approve confirm, deny rejects, switches tick on and off`() {
        val recorder = Recorder()
        val haptics = AppHaptics(recorder)

        haptics.confirm()
        haptics.reject()
        haptics.toggle(on = true)
        haptics.toggle(on = false)

        assertEquals(
            listOf(
                HapticFeedbackType.Confirm, HapticFeedbackType.Reject,
                HapticFeedbackType.ToggleOn, HapticFeedbackType.ToggleOff,
            ),
            recorder.types,
        )
    }

    @Test
    fun `steps tick, drags cross a threshold, deletes press firmly`() {
        val recorder = Recorder()
        val haptics = AppHaptics(recorder)

        haptics.tick()
        haptics.threshold()
        haptics.longPress()

        assertEquals(
            listOf(
                HapticFeedbackType.SegmentTick, HapticFeedbackType.GestureThresholdActivate,
                HapticFeedbackType.LongPress,
            ),
            recorder.types,
        )
    }

    @Test
    fun `a press gives about 3dp, so wide rows barely move and small icons visibly do`() {
        assertEquals(0.94f, pressScaleFor(longSideDp = 40f), 0.0001f)
        assertEquals(0.985f, pressScaleFor(longSideDp = 360f), 0.0001f)
        assertEquals(0.97f, pressScaleFor(longSideDp = 100f), 0.0001f)
        assertEquals(PRESSED_SCALE, pressScaleFor(longSideDp = 0f), 0f)
    }

    @Test
    fun `a press scales to 97 percent unless animations are off`() {
        assertEquals(0.97f, pressedScale(pressed = true, reducedMotion = false), 0f)
        assertEquals(1f, pressedScale(pressed = true, reducedMotion = true), 0f)
        assertEquals(1f, pressedScale(pressed = false, reducedMotion = false), 0f)
    }

    @Test
    fun `the system animator scale decides reduced motion`() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        assertTrue(isReducedMotion(resolver))

        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        assertFalse(isReducedMotion(resolver))
    }
}
