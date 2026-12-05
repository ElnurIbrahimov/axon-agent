package me.rerere.rikkahub.ui.pages.today

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.Serializable
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppTabs
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.research.ResearchClearAction
import me.rerere.rikkahub.ui.pages.research.ResearchHistoryList
import me.rerere.rikkahub.ui.pages.runs.RunsBody
import me.rerere.rikkahub.ui.pages.runs.RunsViewModel
import me.rerere.rikkahub.ui.pages.timeline.TimelineBody
import me.rerere.rikkahub.ui.pages.timeline.TimelineRecapAction
import me.rerere.rikkahub.utils.only
import org.koin.androidx.compose.koinViewModel

@Serializable
enum class HubTab { Today, Timeline, Runs }

/**
 * Activity: Today, the Timeline and the Runs (agent activity, with research behind its Research
 * chip) on one page with three tabs. The old Today, Timeline, Agent activity, Research and
 * History routes all open it on their tab.
 */
@Composable
fun TodayHubPage(initialTab: HubTab, runsKind: String? = null) {
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    val nav = LocalNavController.current
    TodayHubScreen(
        tab = tab,
        onTabChange = { tab = it },
        actions = {
            when (tab) {
                HubTab.Today -> TodayRefreshAction()
                HubTab.Timeline -> TimelineRecapAction()
                HubTab.Runs -> {
                    // Clearing finished research only means something while research is shown.
                    val runsVm: RunsViewModel = koinViewModel()
                    val kind by runsVm.kindFilter.collectAsStateWithLifecycle()
                    if (kind == AgentRunKind.Research) ResearchClearAction()
                }
            }
            // The Timeline has its own chart icon (Recap); two side by side read as a mistake.
            if (tab != HubTab.Timeline) {
                IconButton(onClick = { nav.navigate(Screen.Stats) }) {
                    Icon(HugeIcons.ChartColumn, contentDescription = stringResource(R.string.drawer_tile_stats))
                }
            }
        },
        today = { padding -> TodayBody(padding, onTab = { tab = it }) },
        timeline = { padding -> TimelineBody(padding) },
        runs = { padding -> RunsBody(padding, research = { ResearchHistoryList(it) }, initialKind = runsKind) },
    )
}

@Composable
internal fun TodayHubScreen(
    tab: HubTab,
    onTabChange: (HubTab) -> Unit,
    actions: @Composable RowScope.() -> Unit,
    today: @Composable (PaddingValues) -> Unit,
    timeline: @Composable (PaddingValues) -> Unit,
    runs: @Composable (PaddingValues) -> Unit,
) {
    // A tab switch disposes the hidden body; its scroll position and search are kept here.
    val tabStates = rememberSaveableStateHolder()
    // The title names the tab on show: the Runs row in the drawer used to open a page called Today.
    AppPage(
        title = stringResource(hubTitle(tab)),
        actions = actions,
    ) { padding ->
        // Lazy slices of the page padding: read at layout, so the collapsing title does not
        // recompose the tabs and the body on every frame.
        val sides = padding.only(start = true, end = true)
        Column(modifier = Modifier.fillMaxSize().padding(padding.only(top = true))) {
            AppTabs(
                tabs = listOf(
                    stringResource(R.string.today_title),
                    stringResource(R.string.timeline_title),
                    stringResource(R.string.hub_tab_runs),
                ),
                selectedIndex = tab.ordinal,
                onSelect = { onTabChange(HubTab.entries[it]) },
                modifier = Modifier
                    .padding(sides)
                    .padding(bottom = 8.dp),
            )
            val body = padding.only(start = true, end = true, bottom = true)
            tabStates.SaveableStateProvider(tab) {
                when (tab) {
                    HubTab.Today -> today(body)
                    HubTab.Timeline -> timeline(body)
                    HubTab.Runs -> runs(body)
                }
            }
        }
    }
}

/** The page title for [tab]: the same words as the tab. */
internal fun hubTitle(tab: HubTab): Int = when (tab) {
    HubTab.Today -> R.string.today_title
    HubTab.Timeline -> R.string.timeline_title
    HubTab.Runs -> R.string.hub_tab_runs
}
