package me.rerere.rikkahub.ui.theme

import android.app.Application
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import me.rerere.rikkahub.ui.hooks.readColorMode
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The system bar icons follow the app's effective dark state, not the phone's: app Dark with the
 * phone light must still give light icons, and again after a configuration change, when
 * enableEdgeToEdge re-applies its own look.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SystemBarAppearanceTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun controller(): WindowInsetsControllerCompat =
        WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView)

    @Test
    fun `the app's own colour mode decides dark, the system's only when it is System`() {
        assertTrue(isAppDark(ColorMode.DARK, systemDark = false))
        assertFalse(isAppDark(ColorMode.LIGHT, systemDark = true))
        assertTrue(isAppDark(ColorMode.SYSTEM, systemDark = true))
        assertFalse(isAppDark(ColorMode.SYSTEM, systemDark = false))
    }

    @Test
    fun `the activity reads the stored colour mode for its bar style, System when unset`() {
        val context = compose.activity
        assertEquals(ColorMode.SYSTEM, context.readColorMode())

        context.writeStringPreference("colorMode", ColorMode.DARK.name)

        assertEquals(ColorMode.DARK, context.readColorMode())
    }

    @Test
    fun `a dark app gets light bar icons, and keeps them after a configuration change resets the bars`() {
        val configuration = mutableStateOf(Configuration(compose.activity.resources.configuration))
        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides configuration.value) {
                SystemBarAppearance(darkTheme = true)
            }
        }
        compose.runOnIdle {
            assertFalse(controller().isAppearanceLightStatusBars)
            assertFalse(controller().isAppearanceLightNavigationBars)
        }

        // What enableEdgeToEdge's re-run does when the phone's dark mode flips.
        compose.runOnIdle {
            controller().isAppearanceLightStatusBars = true
            controller().isAppearanceLightNavigationBars = true
            configuration.value = Configuration(configuration.value).apply {
                uiMode = uiMode xor Configuration.UI_MODE_NIGHT_MASK
            }
        }

        compose.runOnIdle {
            assertEquals(false, controller().isAppearanceLightStatusBars)
            assertEquals(false, controller().isAppearanceLightNavigationBars)
        }
    }

    @Test
    fun `switching the app to light gives dark bar icons`() {
        val dark = mutableStateOf(true)
        compose.setContent { SystemBarAppearance(darkTheme = dark.value) }
        compose.runOnIdle { assertFalse(controller().isAppearanceLightStatusBars) }

        compose.runOnIdle { dark.value = false }

        compose.runOnIdle {
            assertTrue(controller().isAppearanceLightStatusBars)
            assertTrue(controller().isAppearanceLightNavigationBars)
        }
    }
}
