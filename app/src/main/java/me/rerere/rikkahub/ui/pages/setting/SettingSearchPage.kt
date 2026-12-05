package me.rerere.rikkahub.ui.pages.setting

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Tick01
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.OutlinedNumberInput
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import me.rerere.search.net.SearchEngineHealth
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch

@Composable
fun SettingSearchPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val lazyListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val nav = LocalNavController.current
    var showAddDialog by remember { mutableStateOf(false) }

    AppPage(
        title = stringResource(R.string.setting_page_search_title),
        actions = {
            IconButton(
                onClick = { showAddDialog = true }
            ) {
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.setting_page_search_add_provider)
                )
            }
        },
    ) { padding ->
        val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
            // The caption item at lazy index 0 shifts the
            // reorderable section by one; the library reports raw lazy indices, so subtract
            // the offset (mirrors ModelList.kt's favoriteStartIndex compensation). Without
            // this, drag-to-reprioritize moved the wrong provider, silently corrupting the
            // fallback order, and the last slot was undraggable because the target index
            // failed the size bounds check.
            val fromIndex = from.index - 1
            val toIndex = to.index - 1

            if (fromIndex >= 0 && toIndex >= 0 && fromIndex < settings.searchServices.size && toIndex < settings.searchServices.size) {
                val newServices = settings.searchServices.toMutableList().apply {
                    add(toIndex, removeAt(fromIndex))
                }
                // Free-search round - the primary provider is index-based, so keep the
                // selection attached to the same ENGINE across reorders: drag-to-prioritize
                // must never silently switch which provider answers first.
                val selectedId = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id
                val newSelected = if (selectedId != null) {
                    newServices.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 }
                        ?: settings.searchServiceSelected
                } else {
                    settings.searchServiceSelected
                }
                vm.updateSettings { latest -> latest.copy(searchServices = newServices, searchServiceSelected = newSelected) }
            }
        }
        val haptic = LocalHapticFeedback.current

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            state = lazyListState
        ) {
            item("fallback_caption") {
                Text(
                    text = stringResource(R.string.search_page_fallback_caption),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            items(settings.searchServices, key = { it.id }) { service ->
                ReorderableItem(
                    state = reorderableState,
                    key = service.id
                ) { isDragging ->
                    SearchProviderCard(
                        service = service,
                        isPrimary = settings.searchServices.indexOf(service) == settings.searchServiceSelected,
                        onEdit = {
                            nav.navigate(Screen.SettingSearchDetail(service.id.toString()))
                        },
                        onDelete = {
                            if (settings.searchServices.size > 1) {
                                val index = settings.searchServices.indexOf(service)
                                val newServices = settings.searchServices.toMutableList()
                                newServices.removeAt(index)
                                val selectedId = settings.searchServices.getOrNull(settings.searchServiceSelected)?.id
                                val newSelected = if (selectedId != null && selectedId != service.id) {
                                    newServices.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 } ?: 0
                                } else {
                                    // The primary itself was deleted - clamp to a sane index.
                                    settings.searchServiceSelected.coerceIn(0, newServices.lastIndex)
                                }
                                vm.updateSettings { latest -> latest.copy(searchServices = newServices, searchServiceSelected = newSelected) }
                            }
                        },
                        canDelete = settings.searchServices.size > 1,
                        // The "Primary" badge used to have no way to move here; only the composer could.
                        onMakePrimary = {
                            vm.updateSettings { latest ->
                                latest.copy(
                                    searchServiceSelected = primaryIndexFor(latest.searchServices, service.id, latest.searchServiceSelected),
                                )
                            }
                        },
                        modifier = Modifier
                            .scale(if (isDragging) 0.95f else 1f)
                            .animateItem()
                            .longPressDraggableHandle(
                                onDragStarted = {
                                    haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                },
                                onDragStopped = {
                                    haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                }
                            )
                    )
                }
            }

            item("common_options") {
                CommonOptions(
                    settings = settings,
                    onUpdate = { options ->
                        vm.updateSettings { latest -> latest.copy(searchCommonOptions = options) }
                    },
                    onUpdateWebFetchTools = { enabled ->
                        vm.updateSettings { latest -> latest.copy(enableWebFetchTools = enabled) }
                    }
                )
            }

            item("domain_rules") {
                DomainRulesSection(
                    blocked = settings.searchBlockedDomains,
                    boosted = settings.searchBoostedDomains,
                    onSave = { blocked, boosted ->
                        vm.updateSettings { latest -> latest.copy(
                                searchBlockedDomains = blocked,
                                searchBoostedDomains = boosted,
                            ) }
                    },
                )
            }

            item("engine_health") {
                EngineHealthSection(services = settings.searchServices)
            }
        }
    }

    if (showAddDialog) {
        AddProviderDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { options ->
                showAddDialog = false
                // Prepending shifts every existing index by one;
                // without the matching shift the primary silently rebinds to the provider
                // that used to sit at the old index (mirrors the reorder/delete paths).
                vm.updateSettings { latest -> latest.copy(
                        searchServices = listOf(options) + latest.searchServices,
                        searchServiceSelected = (latest.searchServiceSelected + 1)
                            .coerceIn(0, latest.searchServices.size),
                    ) }
                scope.launch {
                    lazyListState.animateScrollToItem(0)
                }
            }
        )
    }
}

@Composable
private fun AddProviderDialog(
    onDismiss: () -> Unit,
    onConfirm: (SearchServiceOptions) -> Unit
) {
    var selectedType by remember {
        mutableStateOf(SearchServiceOptions.TYPES.keys.first())
    }

    // The kit's dialog surface (as AppConfirmDialog), so the raised tiles stand out on it.
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        title = {
            Text(stringResource(R.string.setting_page_search_add_provider))
        },
        text = {
            LazyColumn(
                modifier = Modifier.selectableGroup(),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(SearchServiceOptions.TYPES.keys.toList()) { type ->
                    val name = SearchServiceOptions.TYPES[type] ?: "Unknown"
                    val isSelected = selectedType == type
                    // Flat tiles, not cards: a dialog is already the card (R18). The selected one
                    // takes the soft accent and a tick, so it does not rest on colour alone.
                    val contentColor = if (isSelected) {
                        MaterialTheme.appSurfaces.onAccentContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(
                                if (isSelected) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.raised
                            )
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { selectedType = type },
                            )
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        AutoAIIcon(
                            name = name,
                            modifier = Modifier.size(28.dp)
                        )
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = contentColor,
                            modifier = Modifier.weight(1f),
                        )
                        if (isSelected) {
                            Icon(
                                imageVector = HugeIcons.Tick01,
                                contentDescription = null,
                                tint = contentColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            AppPrimaryButton(
                onClick = {
                    val instance = SearchServiceOptions.FACTORIES.getValue(selectedType)()
                    onConfirm(instance)
                }
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@Composable
private fun SearchProviderCard(
    service: SearchServiceOptions,
    isPrimary: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    canDelete: Boolean,
    onMakePrimary: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showMenu by remember { mutableStateOf(false) }

    AppCard(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AutoAIIcon(
                name = service.displayName,
                modifier = Modifier.size(32.dp)
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = service.displayName,
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (isPrimary) {
                        Text(
                            text = stringResource(R.string.search_page_primary_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.appSurfaces.onAccentContainer,
                            modifier = Modifier
                                .border(1.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.extraSmall)
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                SearchAbilityTagLine(options = service)
            }

            IconButton(onClick = { showMenu = true }) {
                Icon(
                    imageVector = HugeIcons.MoreVertical,
                    contentDescription = stringResource(R.string.accessibility_more_options)
                )
                AppDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false }
                ) {
                    if (!isPrimary) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.search_page_make_primary)) },
                            onClick = {
                                showMenu = false
                                onMakePrimary()
                            },
                            leadingIcon = {
                                Icon(HugeIcons.Tick01, contentDescription = null)
                            }
                        )
                    }
                    AppMenuItem(
                        text = { Text(stringResource(R.string.edit)) },
                        onClick = {
                            showMenu = false
                            onEdit()
                        },
                        leadingIcon = {
                            Icon(HugeIcons.PencilEdit01, contentDescription = null)
                        }
                    )
                    AppMenuItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.delete)) },
                        onClick = {
                            showMenu = false
                            onDelete()
                        },
                        leadingIcon = {
                            Icon(HugeIcons.Delete01, contentDescription = null)
                        },
                        enabled = canDelete
                    )
                }
            }

        }
    }
}

@Composable
fun SearchAbilityTagLine(
    modifier: Modifier = Modifier,
    options: SearchServiceOptions
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
    ) {
        Tag(
            type = TagType.DEFAULT,
        ) {
            Text(stringResource(R.string.search_ability_search))
        }
        if (SearchService.getService(options).scrapingParameters(options) != null) {
            Tag(
                type = TagType.DEFAULT,
            ) {
                Text(stringResource(R.string.search_ability_scrape))
            }
        }
    }
}

@Composable
private fun CommonOptions(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    onUpdate: (SearchCommonOptions) -> Unit,
    onUpdateWebFetchTools: (Boolean) -> Unit
) {
    var commonOptions by remember(settings.searchCommonOptions) {
        mutableStateOf(settings.searchCommonOptions)
    }
    AppCard {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.setting_page_search_common_options),
                style = MaterialTheme.typography.titleMedium
            )

            FormItem(
                label = {
                    Text(stringResource(R.string.setting_page_search_result_size))
                }
            ) {
                OutlinedNumberInput(
                    value = commonOptions.resultSize,
                    onValueChange = {
                        // Keep the value in the supported range: a negative
                        // number hard-failed every engine and 0 read as a fake anti-bot block.
                        commonOptions = commonOptions.copy(
                            resultSize = it.coerceIn(
                                SearchCommonOptions.RESULT_SIZE_MIN,
                                SearchCommonOptions.RESULT_SIZE_MAX,
                            )
                        )
                        onUpdate(commonOptions)
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            FormItem(
                label = {
                    Text(stringResource(R.string.setting_page_search_web_fetch_tools_title))
                },
                description = {
                    Text(stringResource(R.string.setting_page_search_web_fetch_tools_desc))
                },
                tail = {
                    Switch(
                        checked = settings.enableWebFetchTools,
                        onCheckedChange = onUpdateWebFetchTools
                    )
                }
            )
        }
    }
}

/**
 * Ops round - user domain rules for search results: blocked hosts (and their subdomains)
 * are dropped from every search, boosted hosts move to the front. Comma/semicolon/newline
 * separated; normalized on save.
 */
@Composable
private fun DomainRulesSection(
    blocked: List<String>,
    boosted: List<String>,
    onSave: (List<String>, List<String>) -> Unit,
) {
    var blockedText by remember(blocked) { mutableStateOf(blocked.joinToString(", ")) }
    var boostedText by remember(boosted) { mutableStateOf(boosted.joinToString(", ")) }

    AppCard {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.search_domains_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.search_domains_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppTextField(
                value = blockedText,
                onValueChange = { blockedText = it },
                modifier = Modifier.fillMaxWidth(),
                labelText = stringResource(R.string.search_domains_blocked),
                placeholder = { Text(stringResource(R.string.search_domains_example)) },
                singleLine = true,
            )
            AppTextField(
                value = boostedText,
                onValueChange = { boostedText = it },
                modifier = Modifier.fillMaxWidth(),
                labelText = stringResource(R.string.search_domains_boosted),
                placeholder = { Text(stringResource(R.string.search_domains_example)) },
                singleLine = true,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                AppQuietButton(
                    onClick = { onSave(parseDomainRules(blockedText), parseDomainRules(boostedText)) },
                    accent = true,
                ) {
                    Text(stringResource(R.string.save))
                }
            }
        }
    }
}

/** Pure: parse a raw domain-rule string into a normalized, de-duplicated list. */
internal fun parseDomainRules(raw: String): List<String> =
    raw.split(',', ';', '\n')
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() }
        .distinct()

/**
 * Ops round - per-engine health for this session, fed by the search chain: a coloured dot
 * plus the last outcome/reason for every configured engine.
 */
@Composable
private fun EngineHealthSection(services: List<SearchServiceOptions>) {
    val health by SearchEngineHealth.snapshots.collectAsStateWithLifecycle()
    val nowMs = System.currentTimeMillis()

    AppCard {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.search_health_title),
                style = MaterialTheme.typography.titleSmall,
            )
            services.forEach { service ->
                val snapshot = health[service.id.toString()]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(engineHealthColor(snapshot), CircleShape),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = service.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = engineHealthLine(snapshot, nowMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun engineHealthColor(snapshot: SearchEngineHealth.Snapshot?): Color = when (snapshot?.state) {
    null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    // Green, not primary: in Clay, primary and error are both terracotta-red.
    SearchEngineHealth.State.HEALTHY -> MaterialTheme.appSurfaces.success
    SearchEngineHealth.State.DEGRADED -> MaterialTheme.colorScheme.tertiary
    SearchEngineHealth.State.FAILING -> MaterialTheme.colorScheme.error
}

@Composable
private fun engineHealthLine(snapshot: SearchEngineHealth.Snapshot?, nowMs: Long): String = when {
    snapshot == null -> stringResource(R.string.search_health_unknown)
    // A failure reason without its age is half the story: both
    // unhealthy states append "when it was last OK".
    snapshot.state == SearchEngineHealth.State.FAILING ->
        stringResource(R.string.search_health_failing, snapshot.consecutiveFailures, snapshot.lastReason.orEmpty()) +
            " · " + engineHealthAgo(snapshot.lastOkAtMs, nowMs)
    snapshot.state == SearchEngineHealth.State.DEGRADED ->
        stringResource(R.string.search_health_degraded, snapshot.lastReason.orEmpty()) +
            " · " + engineHealthAgo(snapshot.lastOkAtMs, nowMs)
    else -> stringResource(R.string.search_health_ok, engineHealthAgo(snapshot.lastOkAtMs, nowMs))
}

/** Compact age for the health line: "<1m" / "12m" / "3h". */
internal fun engineHealthAgo(atMs: Long?, nowMs: Long): String {
    if (atMs == null) return "-"
    val elapsed = (nowMs - atMs).coerceAtLeast(0L)
    return when {
        elapsed < 60_000 -> "<1m"
        elapsed < 3_600_000 -> "${elapsed / 60_000}m"
        else -> "${elapsed / 3_600_000}h"
    }
}

/** The primary index once the engine [id] is picked to be tried first; unchanged when it is gone. */
internal fun primaryIndexFor(services: List<SearchServiceOptions>, id: kotlin.uuid.Uuid, current: Int): Int =
    services.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: current
