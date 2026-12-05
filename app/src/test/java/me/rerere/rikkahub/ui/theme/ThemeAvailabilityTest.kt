package me.rerere.rikkahub.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeAvailabilityTest {

    @Test
    fun `unsupported platform with default request exposes manual themes`() {
        val availability = themeAvailability(requested = true, sdkInt = 30)
        assertFalse(availability.supported)
        assertFalse(availability.active)
        assertTrue(availability.showManualThemes)
    }

    @Test
    fun `API 26 and 30 behave the same`() {
        listOf(26, 30).forEach { sdk ->
            val availability = themeAvailability(requested = true, sdkInt = sdk)
            assertFalse("sdk=$sdk", availability.active)
            assertTrue("sdk=$sdk", availability.showManualThemes)
        }
    }

    @Test
    fun `supported platform keeps dynamic color active when requested`() {
        listOf(31, 35).forEach { sdk ->
            val availability = themeAvailability(requested = true, sdkInt = sdk)
            assertTrue("sdk=$sdk", availability.supported)
            assertTrue("sdk=$sdk", availability.active)
            assertFalse("sdk=$sdk", availability.showManualThemes)
        }
    }

    @Test
    fun `supported platform with dynamic color off shows manual themes`() {
        val availability = themeAvailability(requested = false, sdkInt = 35)
        assertTrue(availability.supported)
        assertFalse(availability.active)
        assertTrue(availability.showManualThemes)
    }

    @Test
    fun `requested flag never changes platform capability`() {
        assertEquals(
            ThemeAvailability(supported = false, active = false),
            themeAvailability(requested = true, sdkInt = 30),
        )
        assertEquals(
            ThemeAvailability(supported = true, active = false),
            themeAvailability(requested = false, sdkInt = 31),
        )
    }
}
