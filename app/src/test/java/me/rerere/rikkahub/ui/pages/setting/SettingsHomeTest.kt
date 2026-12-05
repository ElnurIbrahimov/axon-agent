package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.time.LocalDate
import java.time.ZoneOffset
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.PresetThemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The settings home: the assistant card, then eight groups, each opening its page of rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsHomeTest {

    @get:Rule
    val compose = createComposeRule()

    private fun renderHome(
        onNavigate: (Screen) -> Unit,
        onOpenAssistant: () -> Unit = {},
        needsProvider: Boolean = false,
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    SettingsHome(
                        assistantName = "Rikka",
                        modelName = "gpt-5",
                        needsProvider = needsProvider,
                        developerMode = false,
                        onNavigate = onNavigate,
                        onOpenAssistant = onOpenAssistant,
                    )
                }
            }
        }
    }

    private fun renderGroup(id: SettingsGroupId, developerMode: Boolean, opened: MutableList<SettingsRow>) {
        val group = SettingsTree.first { it.id == id }
        // Three providers; the Models and About groups ask for no status that needs Koin.
        val settings = Settings.dummy().copy(providers = List(3) { ProviderSetting.OpenAI() })
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    val statuses = rememberSettingsStatuses(group, settings)
                    SettingsGroupContent(
                        group = group,
                        developerMode = developerMode,
                        statusFor = { row -> row.status?.let { statuses[it] } },
                        onRow = { opened += it },
                    )
                }
            }
        }
    }

    @Test
    fun `the assistant card opens the current assistant and lists all assistants`() {
        val screens = mutableListOf<Screen>()
        var opened = false
        renderHome(onNavigate = { screens += it }, onOpenAssistant = { opened = true })

        compose.onNodeWithText("gpt-5").assertExists()
        compose.onNodeWithText("Rikka").performClick()
        compose.onNodeWithText("All assistants").performClick()

        assertTrue(opened)
        assertEquals(listOf<Screen>(Screen.Assistant), screens)
    }

    @Test
    fun `each of the eight groups opens its group page`() {
        val screens = mutableListOf<Screen>()
        renderHome(onNavigate = { screens += it })

        listOf(
            "Models & providers", "Chat & appearance", "Search & research", "Automation",
            "Connections", "Privacy & safety", "Backup & data", "About",
        ).forEach { compose.onNodeWithText(it).performScrollTo().performClick() }

        assertEquals(SettingsGroupId.entries.map { Screen.SettingGroup(it.name) }, screens)
    }

    @Test
    fun `the search bar and the provider warning lead where they say`() {
        val screens = mutableListOf<Screen>()
        renderHome(onNavigate = { screens += it }, needsProvider = true)

        compose.onNodeWithText("Search settings…").performClick()
        compose.onNodeWithText("Configure").performClick()

        assertEquals(listOf(Screen.SettingsSearch, Screen.SettingProvider), screens)
    }

    @Test
    fun `a group page shows its rows with status values and opens them`() {
        val opened = mutableListOf<SettingsRow>()
        renderGroup(SettingsGroupId.Models, developerMode = false, opened = opened)

        // The provider count replaces the row's description on a grey line under its title.
        val title = compose.onNodeWithText("Providers", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText("3 providers", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the status sits under the title", status.top >= title.bottom)
        assertEquals(title.left, status.left, 0.5f)
        compose.onNodeWithText("Providers").performClick()

        assertEquals(Screen.SettingProvider, opened.single().route)
    }

    @Test
    fun `developer rows show only in developer mode`() {
        renderGroup(SettingsGroupId.About, developerMode = false, opened = mutableListOf())
        compose.onNodeWithText("Debug").assertDoesNotExist()
    }

    @Test
    fun `developer mode shows the debug row`() {
        renderGroup(SettingsGroupId.About, developerMode = true, opened = mutableListOf())
        compose.onNodeWithText("Debug").performScrollTo().assertExists()
    }

    @Test
    fun `colour mode is three picture tiles in a row, the current one selected, a tap picks a mode`() {
        val picked = mutableListOf<ColorMode>()
        val group = SettingsTree.first { it.id == SettingsGroupId.ChatAppearance }
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    SettingsGroupContent(
                        group = group,
                        developerMode = false,
                        statusFor = { null },
                        onRow = {},
                        colorMode = ColorMode.DARK,
                        onColorMode = { picked += it },
                    )
                }
            }
        }
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

        compose.onAllNodes(radio).assertCountEquals(3)
        compose.onNodeWithText("Dark").assert(radio).assertIsSelected()
        compose.onNodeWithText("Light").assertIsNotSelected()
        compose.onNodeWithText("System").assertIsNotSelected()
        compose.onAllNodes(isSelected()).assertCountEquals(1)
        // Light, Dark, System from left to right, side by side.
        val lefts = listOf("Light", "Dark", "System").map { compose.onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
        assertTrue(lefts[0].right <= lefts[1].left && lefts[1].right <= lefts[2].left)
        assertEquals(lefts[0].top, lefts[2].top, 0.5f)
        compose.onNodeWithText("Light").performClick()

        assertEquals(listOf(ColorMode.LIGHT), picked)
    }

    @Test
    fun `backup age reads off, today or days ago`() {
        val today = LocalDate.of(2026, 11, 3)
        val zone = ZoneOffset.UTC

        assertEquals(BackupAge.Off, backupAge(0L, today, zone))
        assertEquals(BackupAge.Today, backupAge(today.atTime(12, 0).toInstant(zone).toEpochMilli(), today, zone))
        assertEquals(BackupAge.DaysAgo(3), backupAge(today.minusDays(3).atStartOfDay(zone).toInstant().toEpochMilli(), today, zone))
    }

    @Test
    fun `every preset names its own theme in the status value`() {
        assertEquals(R.string.theme_name_clay, presetThemeNameRes("clay"))
        assertEquals(R.string.theme_name_claude, presetThemeNameRes("claude"))
        val names = PresetThemes.map { presetThemeNameRes(it.id) }
        assertTrue("no preset resolves to 0: ${PresetThemes.map { it.id }}", names.none { it == 0 })
        assertEquals(
            "each preset resolves to its own name, so a new preset cannot fall back to Paper & Clay",
            PresetThemes.size,
            names.distinct().size,
        )
    }
}
