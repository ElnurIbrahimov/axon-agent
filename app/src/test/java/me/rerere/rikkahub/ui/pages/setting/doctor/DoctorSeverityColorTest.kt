package me.rerere.rikkahub.ui.pages.setting.doctor

import me.rerere.rikkahub.ui.theme.darkExtendColors
import me.rerere.rikkahub.ui.theme.lightExtendColors
import me.rerere.rikkahub.ui.theme.presets.ClayDarkScheme
import me.rerere.rikkahub.ui.theme.presets.ClayLightScheme
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.ui.theme.textContrastRatio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The doctor's severity colours colour the summary counts, so each must read as text on the card. */
class DoctorSeverityColorTest {

    @Test
    fun `every severity reads as text on the card in both clay modes and no two match`() {
        listOf(
            Triple("light", ClayLightScheme to lightExtendColors(), ClaySurfacesLight.card),
            Triple("dark", ClayDarkScheme to darkExtendColors(), ClaySurfacesDark.card),
        ).forEach { (mode, theme, card) ->
            val colors = Severity.entries.associateWith { severityColor(it, theme.first, theme.second) }
            colors.forEach { (severity, color) ->
                val ratio = textContrastRatio(color, card)
                assertTrue("$mode $severity is $ratio:1 on the card, needs 4.5:1", ratio >= 4.5)
            }
            assertEquals("$mode severities share a colour: $colors", colors.size, colors.values.toSet().size)
        }
    }
}
