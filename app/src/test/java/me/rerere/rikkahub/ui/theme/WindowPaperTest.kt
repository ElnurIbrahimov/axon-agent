package me.rerere.rikkahub.ui.theme

import android.app.Application
import android.content.Context
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The window and splash behind the first frame are Clay's own page colour, so a cold start does not flash. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WindowPaperTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the window paper is the clay page background in light and dark`() {
        assertEquals(ClayThemePreset.getColorScheme(dark = false).background.toArgb(), context.getColor(R.color.axon_paper_light))
        assertEquals(ClayThemePreset.getColorScheme(dark = true).background.toArgb(), context.getColor(R.color.axon_paper_dark))
    }

    @Config(qualifiers = "notnight")
    @Test
    fun `the splash colour is the light page in day mode`() {
        assertEquals(ClayThemePreset.getColorScheme(dark = false).background.toArgb(), context.getColor(R.color.axon_paper))
    }

    @Config(qualifiers = "night")
    @Test
    fun `the splash colour is the dark page in night mode`() {
        assertEquals(ClayThemePreset.getColorScheme(dark = true).background.toArgb(), context.getColor(R.color.axon_paper))
    }
}
