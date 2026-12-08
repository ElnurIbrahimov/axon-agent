package me.rerere.rikkahub.ui.pages.personal

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppFab
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppScrollableTabRow
import me.rerere.rikkahub.ui.components.ui.AppSnackbarHost
import me.rerere.rikkahub.ui.pages.commitments.CommitmentsBody
import me.rerere.rikkahub.ui.pages.entities.EntitiesBody
import me.rerere.rikkahub.ui.pages.ideas.IdeasBody
import me.rerere.rikkahub.ui.pages.journal.JournalBody
import me.rerere.rikkahub.ui.pages.knows.KnowsYouBody
import me.rerere.rikkahub.ui.pages.memoryreview.MemoryReviewBody
import me.rerere.rikkahub.utils.only

/** The Me page's tabs, in the order they show. */
@Serializable
enum class MeTab { Commitments, Journal, Ideas, People, KnowsYou, MemoryReview }

/**
 * Me: his commitments, the decision journal, his ideas, the people in his memories, how well Axon
 * knows him and the memory check, one page with six tabs. The old Commitments, Journal, Ideas,
 * People, Knows-you and Memory-review routes (Today's links, notifications, the widget, intents)
 * open it on their tab. Each tab builds its own ViewModel the first time it is shown, so opening
 * the page does not start the memory check.
 */
@Composable
fun MePage(initialTab: MeTab) {
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    val snackbarHostState = remember { SnackbarHostState() }
    // Commitments' gear and + sit in the page's frame, so the two sheets they open are flagged here.
    var commitmentAdd by remember { mutableStateOf(false) }
    var commitmentSettings by remember { mutableStateOf(false) }
    MeScreen(
        tab = tab,
        onTabChange = { tab = it },
        snackbarHostState = snackbarHostState,
        actions = {
            if (tab == MeTab.Commitments) {
                IconButton(onClick = { commitmentSettings = true }) {
                    Icon(HugeIcons.Settings02, contentDescription = stringResource(R.string.commitments_settings_title))
                }
            }
        },
        floatingActionButton = {
            if (tab == MeTab.Commitments) {
                AppFab(
                    onClick = { commitmentAdd = true },
                    icon = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.commitments_add_title),
                )
            }
        },
        body = { shown, padding, scope ->
            when (shown) {
                MeTab.Commitments -> CommitmentsBody(
                    padding = padding,
                    showAdd = commitmentAdd,
                    onShowAddChange = { commitmentAdd = it },
                    showSettings = commitmentSettings,
                    onShowSettingsChange = { commitmentSettings = it },
                )
                MeTab.Journal -> JournalBody(padding)
                MeTab.Ideas -> IdeasBody(padding, onOpenJournal = { tab = MeTab.Journal })
                MeTab.People -> EntitiesBody(padding)
                MeTab.KnowsYou -> KnowsYouBody(padding)
                MeTab.MemoryReview -> MemoryReviewBody(
                    padding = padding,
                    snackbar = snackbarHostState,
                    scope = scope,
                    onOpenPeople = { tab = MeTab.People },
                    onOpenCommitments = { tab = MeTab.Commitments },
                    // Opened from the Me row: Done returns to the first tab instead of closing the page.
                    onDone = if (initialTab == MeTab.MemoryReview) null else ({ tab = MeTab.Commitments }),
                )
            }
        },
    )
}

/** The tab labels, in [MeTab] order. */
@Composable
private fun meTabLabels(): List<String> = listOf(
    stringResource(R.string.commitments_title),
    stringResource(R.string.journal_title),
    stringResource(R.string.ideas_title),
    stringResource(R.string.drawer_tile_people),
    stringResource(R.string.me_tab_knows_you),
    stringResource(R.string.me_tab_memory_review),
)

@Composable
internal fun MeScreen(
    tab: MeTab,
    onTabChange: (MeTab) -> Unit,
    snackbarHostState: SnackbarHostState,
    actions: @Composable RowScope.() -> Unit,
    floatingActionButton: @Composable () -> Unit,
    body: @Composable (shown: MeTab, padding: PaddingValues, scope: CoroutineScope) -> Unit,
) {
    // A tab switch disposes the hidden body, so a tab's undo flow runs in this scope instead of
    // its own, and its scroll position and filters are kept in the state holder.
    val scope = rememberCoroutineScope()
    val tabStates = rememberSaveableStateHolder()
    AppPage(
        title = stringResource(R.string.me_title),
        actions = actions,
        snackbarHost = { AppSnackbarHost(hostState = snackbarHostState) },
        floatingActionButton = floatingActionButton,
    ) { padding ->
        // Lazy slices of the page padding: read at layout, so the collapsing title does not
        // recompose the tabs and the body on every frame.
        val sides = padding.only(start = true, end = true)
        Column(modifier = Modifier.fillMaxSize().padding(padding.only(top = true))) {
            val labels = meTabLabels()
            // Six tabs do not fit the segmented control: they scroll, lined up with the page margin.
            AppScrollableTabRow(
                selectedTabIndex = tab.ordinal,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(sides)
                    .padding(bottom = 8.dp),
                edgePadding = 0.dp,
            ) {
                MeTab.entries.forEach { entry ->
                    Tab(
                        selected = entry == tab,
                        onClick = { onTabChange(entry) },
                        text = { Text(labels[entry.ordinal], maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
            val bodyPadding = padding.only(start = true, end = true, bottom = true)
            tabStates.SaveableStateProvider(tab) { body(tab, bodyPadding, scope) }
        }
    }
}
