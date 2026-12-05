package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import kotlin.reflect.KClass
import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The settings map is complete and has no duplicates: every screen is either in SettingsTree
 * exactly once or listed below as not a settings page, and every page the old hubs reached is in
 * the tree. The settings search is generated from the same tree, so it cannot drift from it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsTreeTest {

    /** Screens that are not settings pages, each with the reason. Every other screen is a row or a child. */
    private val notSettingsPages = mapOf(
        "Setting" to "the settings home itself",
        "SettingsSearch" to "opened from the home's search bar",
        "SettingGroup" to "the group pages the tree generates",
        "SettingPreferences" to "removed hub; the route redirects to Chat & appearance",
        "Extensions" to "removed hub; the route redirects to Chat & appearance",
        "SettingResearch" to "Research history lives in the sidebar",
        "SettingAgentActivity" to "Agent activity lives in the sidebar",
        "ResearchReport" to "one report, opened from Research history",
        "Chat" to "the chat itself",
        "ShareHandler" to "the share-sheet entry into a chat",
        "MessageSearch" to "message search, opened from the sidebar and History",
        "History" to "a sidebar page",
        "Favorite" to "a sidebar page",
        "Artifacts" to "a sidebar page",
        "Today" to "the first sidebar page",
        "TodayHub" to "the Activity page (Today, Timeline, Runs), opened from the sidebar",
        "KnowsYou" to "how well Axon knows him, opened from an assistant's Memory page and Today",
        "Ideas" to "his ideas, a page under the sidebar's More",
        "MemoryReview" to "the weekly memory check, opened from Today",
        "Timeline" to "a sidebar page",
        "Commitments" to "a sidebar page",
        "Journal" to "a sidebar page",
        "Entities" to "a sidebar page",
        "Stats" to "a sidebar page",
        "Library" to "the sidebar's library",
        "Translator" to "a sidebar tool",
        "ImageGen" to "a sidebar tool",
        "WebView" to "the in-app browser that links open",
        "Assistant" to "the assistant list, opened from the home's assistant card",
        "AssistantDetail" to "one assistant, opened from the assistant list",
        "AssistantBasic" to "a tab of one assistant's page",
        "AssistantPrompt" to "a tab of one assistant's page",
        "AssistantMemory" to "a tab of one assistant's page",
        "AssistantCompanion" to "a tab of one assistant's page",
        "AssistantRequest" to "a tab of one assistant's page",
        "AssistantMcp" to "a tab of one assistant's page",
        "AssistantLocalTool" to "a tab of one assistant's page",
        "AssistantInjections" to "a tab of one assistant's page",
        "SettingDonate" to "removed page; the route opens About so a saved back stack cannot crash",
    )

    private fun routeCounts(): Map<KClass<out Screen>, Int> =
        SettingsTree
            .flatMap { group -> group.rows.flatMap { row -> listOfNotNull(row.route?.let { it::class }) + row.children } }
            .groupingBy { it }
            .eachCount()

    @Test
    fun `every screen is in the tree exactly once or listed as not a settings page`() {
        val counts = routeCounts()
        val screens = Screen::class.sealedSubclasses
        assertTrue("found no screens", screens.size > 60)
        val wrong = screens.mapNotNull { screen ->
            val name = screen.simpleName!!
            val expected = if (name in notSettingsPages) 0 else 1
            val count = counts[screen] ?: 0
            if (count == expected) null else "$name: $count in SettingsTree, expected $expected"
        }
        assertTrue(
            "every screen is a row or child exactly once, or is listed in notSettingsPages: $wrong",
            wrong.isEmpty(),
        )
    }

    @Test
    fun `every page the old hubs reached appears exactly once`() {
        val counts = routeCounts()
        val oldHubTargets: List<Screen> = listOf(
            Screen.SettingAssist, Screen.SettingModels, Screen.SettingProvider, Screen.SettingSearch,
            Screen.SettingSpeech, Screen.SettingVideoGen, Screen.SettingSubAgents, Screen.SettingWorkflows,
            Screen.SettingScheduledJobs, Screen.SettingMcp, Screen.SettingTelegram, Screen.SettingWeb,
            Screen.SettingBrowser, Screen.SettingTermux, Screen.SettingShizuku, Screen.SettingToolApprovals,
            Screen.SettingPermissions, Screen.SettingAccessibility, Screen.SettingNotifications,
            Screen.SettingDoctor, Screen.Backup, Screen.SettingStorage, Screen.SettingFiles,
            Screen.SettingAbout, Screen.Log, Screen.Developer,
            Screen.SettingPreferencesTheme, Screen.SettingPreferencesNotification,
            Screen.SettingPreferencesGeneral, Screen.SettingPreferencesUI, Screen.SettingPreferencesNetwork,
            Screen.QuickMessages, Screen.Prompts, Screen.Skills, Screen.Workspaces,
        )
        oldHubTargets.forEach { screen ->
            assertEquals("${screen::class.simpleName} in SettingsTree", 1, counts[screen::class] ?: 0)
        }
    }

    @Test
    fun `the home lists the spec's eight groups in order`() {
        assertEquals(SettingsGroupId.entries.toList(), SettingsTree.map { it.id })
    }

    @Test
    fun `every row has text, an icon tint and a route or an action`() {
        SettingsTree.forEach { group ->
            assertTrue(group.titleRes != 0 && group.summaryRes != 0)
            assertTrue("${group.id} tint", group.tint in 0..7)
            group.rows.forEach { row ->
                assertTrue(row.titleRes != 0)
                assertTrue(
                    "${row.titleRes} needs a route or an inline action",
                    row.route != null || row.action != SettingsRowAction.Navigate,
                )
            }
        }
    }

    @Test
    fun `no two rows share a title`() {
        val app = RuntimeEnvironment.getApplication()
        val titles = SettingsTree.flatMap { group -> group.rows.map { app.getString(it.titleRes) } }
        val shared = titles.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue("row titles used more than once: $shared", shared.isEmpty())
    }
}
