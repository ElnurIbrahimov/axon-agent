package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The Debug page's unlabelled buttons point the chat model at nothing, crash the app and fill the
 * database. A long press on About's version row opened it in release builds too; now a release
 * build opens it only in developer mode (the settings list already hid it there).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DebugPageGateTest {

    @get:Rule
    val compose = createComposeRule()

    /** Long-presses the version row on About and returns the pages open afterwards. */
    private fun longPressVersion(developerMode: Boolean, debugBuild: Boolean): List<NavKey> {
        val stack = mutableListOf<NavKey>(Screen.Setting)
        compose.setContent {
            CompositionLocalProvider(
                LocalNavController provides Navigator(stack),
                LocalSettings provides Settings.dummy().copy(developerMode = developerMode),
            ) {
                MaterialTheme { SettingAboutPage(debugBuild = debugBuild) }
            }
        }
        val version = RuntimeEnvironment.getApplication().getString(R.string.about_page_version)
        compose.onNodeWithText(version).performTouchInput { longClick() }
        compose.waitForIdle()
        return stack.toList()
    }

    @Test
    fun `a release build without developer mode stays on About`() {
        assertEquals(listOf<NavKey>(Screen.Setting), longPressVersion(developerMode = false, debugBuild = false))
    }

    @Test
    fun `developer mode opens Debug in a release build`() {
        assertEquals(Screen.Debug, longPressVersion(developerMode = true, debugBuild = false).last())
    }

    @Test
    fun `a debug build opens Debug`() {
        assertEquals(Screen.Debug, longPressVersion(developerMode = false, debugBuild = true).last())
    }

    /** The Debug route in a release build with [settings]: whether it showed, and how often it left. */
    private fun route(settings: Settings): Pair<Boolean, Int> {
        var shown = false
        var left = 0
        compose.setContent {
            DebugPageGate(settings = settings, debugBuild = false, onRefused = { left++ }) { shown = true }
        }
        compose.waitForIdle()
        return shown to left
    }

    @Test
    fun `a restored Debug page waits for the settings instead of closing itself`() {
        // The pre-load placeholder says developerMode = false; it is not his answer yet.
        assertEquals(false to 0, route(Settings.dummy()))
    }

    @Test
    fun `the route closes without developer mode once the settings are read`() {
        val loaded = Settings.dummy().copy(init = false)
        assertEquals(false to 1, route(loaded))
    }

    @Test
    fun `the route shows in developer mode`() {
        assertEquals(true to 0, route(Settings.dummy().copy(init = false, developerMode = true)))
    }

    @Test
    fun `the gate the route shares`() {
        assertFalse(debugPageAllowed(developerMode = false, debugBuild = false))
        assertTrue(debugPageAllowed(developerMode = true, debugBuild = false))
        assertTrue(debugPageAllowed(developerMode = false, debugBuild = true))
    }
}
