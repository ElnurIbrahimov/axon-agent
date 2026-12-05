package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import me.rerere.rikkahub.ui.theme.textContrastRatio
import org.junit.Assert.assertTrue
import org.junit.Test

/** The faint message action icons (copy, regenerate, read aloud...) still read as controls on paper. */
class MessageActionContrastTest {

    @Test
    fun `the action icons reach 3 to 1 on paper in both clay modes`() {
        listOf(false, true).forEach { dark ->
            val scheme = ClayThemePreset.getColorScheme(dark = dark)
            val icon = scheme.onSurfaceVariant.copy(alpha = MessageActionIconAlpha)
            val ratio = textContrastRatio(icon, scheme.background)
            assertTrue("${if (dark) "dark" else "light"} action icon is $ratio:1, needs 3:1", ratio >= 3.0)
        }
    }
}
