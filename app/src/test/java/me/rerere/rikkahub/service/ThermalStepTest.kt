package me.rerere.rikkahub.service

import android.os.PowerManager
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R7.4: every generation was stopped on SEVERE heat, cloud replies included, and again on each
 * status change while the phone stayed hot.
 */
class ThermalStepTest {

    @Test
    fun `heat stops once and re-arms only after cooling below moderate`() {
        assertEquals(ThermalStep(stop = true, armed = false), thermalStep(true, PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(ThermalStep(stop = false, armed = false), thermalStep(false, PowerManager.THERMAL_STATUS_CRITICAL))
        assertEquals(ThermalStep(stop = false, armed = false), thermalStep(false, PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(ThermalStep(stop = false, armed = true), thermalStep(false, PowerManager.THERMAL_STATUS_LIGHT))
    }

    @Test
    fun `only on-device models count`() {
        assertTrue(runsOnDevice(ProviderSetting.LlamaCppLocal()))
        assertFalse(runsOnDevice(ProviderSetting.OpenAI()))
    }
}
