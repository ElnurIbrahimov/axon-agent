package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.draw.clip
import me.rerere.hugeicons.stroke.MoreHorizontal
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.utils.plus
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.SnackbarDuration
import me.rerere.rikkahub.ui.components.ui.AppSnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import android.widget.Toast
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.MagicWand01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Delete02
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.data.ai.USER_PROFILE_MAX_CHARS
import me.rerere.rikkahub.data.ai.memory.memoryChangeDigest
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.SuspectedConflict
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.data.repository.MemoryConsolidationOutcome
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.useEditState
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import me.rerere.rikkahub.utils.RelativeTimeStrings
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.appSurfaces

@Composable
fun AssistantMemoryPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val memoryStats by vm.memoryStats.collectAsStateWithLifecycle()
    val memoryQuery by vm.memoryQueryText.collectAsStateWithLifecycle()
    val memoryScopeIsGlobal by vm.memoryScopeIsGlobal.collectAsStateWithLifecycle()
    val selectedMemoryIds by vm.selectedMemoryIds.collectAsStateWithLifecycle()
    val memorySourceTitles by vm.memorySourceTitles.collectAsStateWithLifecycle()
    val reindexResult by vm.reindexResult.collectAsStateWithLifecycle()
    val embeddingFailure by me.rerere.rikkahub.data.ai.memory.EmbeddingHealth.lastFailure.collectAsStateWithLifecycle()
    val searchTruncated by vm.memorySearchTruncated.collectAsStateWithLifecycle()
    val memoryCleanupResult by vm.memoryCleanupResult.collectAsStateWithLifecycle()
    val conflicts by vm.conflicts.collectAsStateWithLifecycle()
    val conflictScanFailed by vm.conflictScanFailed.collectAsStateWithLifecycle()
    val reviewCandidates by vm.reviewCandidates.collectAsStateWithLifecycle()
    val userProfile by vm.userProfile.collectAsStateWithLifecycle()
    val profileRefreshing by vm.profileRefreshing.collectAsStateWithLifecycle()
    val memoryCleanupRunning by vm.memoryCleanupRunning.collectAsStateWithLifecycle()
    val memoryDeleteResult by vm.memoryDeleteResult.collectAsStateWithLifecycle()
    val memoryTrash by vm.memoryTrash.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showRecentlyDeleted by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    val memoryTitle = stringResource(R.string.assistant_page_tab_memory)
    AppPage(
        title = memoryTitle,
        snackbarHost = { AppSnackbarHost(snackbarHostState) },
        // M7h - export the pool as Markdown, or import pasted notes for the owner to tick.
        actions = {
            MemoryTransferActions(
                scopeId = if (memoryScopeIsGlobal) me.rerere.rikkahub.data.repository.MemoryRepository.GLOBAL_MEMORY_ID else id,
                title = memoryTitle,
                settings = settings,
            )
            IconButton(onClick = { showSettings = true }) {
                Icon(HugeIcons.Settings03, contentDescription = stringResource(R.string.memory_settings_title))
            }
        },
    ) { padding ->
        AssistantMemoryContent(
            innerPadding = padding,
            assistant = assistant,
            memories = memories,
            onUpdateAssistant = { vm.update(it) },
            onDeleteMemory = { vm.deleteMemory(it) },
            onAddMemory = { vm.addMemory(it) },
            onUpdateMemory = { vm.updateMemory(it) },
            onCorrectMemory = { old, fixed -> vm.correctMemory(old, fixed) },
            memoryExtractionEnabled = settings.memoryExtractionEnabled,
            memoryExtractionModelId = settings.memoryExtractionModelId,
            memoryExtractionFromToolsEnabled = settings.memoryExtractionFromToolsEnabled,
            memoryRelevanceCheck = settings.memoryRelevanceCheck,
            onSetMemoryRelevanceCheck = { vm.setMemoryRelevanceCheck(it) },
            memoryInsightsEnabled = settings.memoryInsightsEnabled,
            onSetMemoryInsightsEnabled = { vm.setMemoryInsightsEnabled(it) },
            providers = settings.providers,
            onSetMemoryExtractionEnabled = { vm.setMemoryExtractionEnabled(it) },
            onSetMemoryExtractionFromToolsEnabled = { vm.setMemoryExtractionFromToolsEnabled(it) },
            onSetMemoryExtractionModel = { vm.setMemoryExtractionModel(it) },
            embeddingModelId = settings.embeddingModelId,
            onSetEmbeddingModel = { vm.setEmbeddingModel(it) },
            activeEmbeddingModel = me.rerere.rikkahub.service.resolveEmbeddingModel(settings)
                ?.let { model -> model.displayName.ifBlank { model.modelId } },
            embeddingFailure = embeddingFailure,
            reindexResult = reindexResult,
            onReindexMemories = { vm.reindexMemories() },
            memoryStats = memoryStats,
            memoryQuery = memoryQuery,
            searchTruncated = searchTruncated,
            memoryScopeIsGlobal = memoryScopeIsGlobal,
            selectedMemoryIds = selectedMemoryIds,
            memorySourceTitles = memorySourceTitles,
            onSetMemoryQuery = { vm.setMemoryQuery(it) },
            onToggleMemoryScope = { vm.toggleMemoryScope() },
            onToggleMemorySelection = { vm.toggleMemorySelection(it) },
            onClearMemorySelection = { vm.clearMemorySelection() },
            onDeleteSelectedMemories = { vm.deleteSelectedMemories() },
            memoryDeleteResult = memoryDeleteResult,
            onClearDeleteResult = { vm.consumeMemoryDeleteResult() },
            memoryCleanupResult = memoryCleanupResult,
            memoryCleanupRunning = memoryCleanupRunning,
            onCleanupMemories = { vm.cleanupDuplicateMemories() },
            conflicts = conflicts,
            conflictScanFailed = conflictScanFailed,
            reviewCandidates = reviewCandidates,
            onMarkReviewed = { vm.markMemoryReviewed(it) },
            snackbarHostState = snackbarHostState,
            onUndoDelete = { vm.undoDeleteMemory(it) },
            onCheckConflicts = { vm.checkConflicts() },
            onDismissConflicts = { vm.dismissConflicts() },
            onResolveConflict = { survivor, source -> vm.resolveConflict(survivor, source) },
            onClearCleanupResult = { vm.clearMemoryCleanupResult() },
            onPinMemory = { vm.setMemoryPinned(it) },
            userProfile = userProfile,
            profileRefreshing = profileRefreshing,
            onSaveProfile = { vm.saveProfile(it) },
            onRefreshProfile = { vm.refreshProfile() },
            onOpenRecentlyDeleted = {
                vm.loadMemoryTrash()
                showRecentlyDeleted = true
            },
            learningSection = { MemoryLearningSection(settings = settings, vm = vm) },
            settingsOpen = showSettings,
            onCloseSettings = { showSettings = false },
        )
    }

    if (showRecentlyDeleted) {
        val restoredText = stringResource(R.string.memory_restored)
        val restoreFailedText = stringResource(R.string.memory_restore_failed)
        val scope = rememberCoroutineScope()
        RecentlyDeletedSheet(
            rows = memoryTrash,
            onRestore = { row ->
                vm.restoreMemoryFromTrash(row.id) { ok ->
                    scope.launch { snackbarHostState.showSnackbar(if (ok) restoredText else restoreFailedText) }
                }
            },
            onDismiss = { showRecentlyDeleted = false },
        )
    }
}

@Composable
private fun AssistantMemoryContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    memories: List<AssistantMemory>,
    onUpdateAssistant: (Assistant) -> Unit,
    onAddMemory: (AssistantMemory) -> Unit,
    onUpdateMemory: (AssistantMemory) -> Unit,
    /** "This is wrong" saved: (the row as it was, his fix). */
    onCorrectMemory: (AssistantMemory, AssistantMemory) -> Unit,
    onDeleteMemory: (AssistantMemory) -> Unit,
    memoryExtractionEnabled: Boolean,
    memoryExtractionModelId: Uuid,
    memoryExtractionFromToolsEnabled: Boolean,
    memoryRelevanceCheck: Boolean,
    onSetMemoryRelevanceCheck: (Boolean) -> Unit,
    memoryInsightsEnabled: Boolean,
    onSetMemoryInsightsEnabled: (Boolean) -> Unit,
    providers: List<ProviderSetting>,
    onSetMemoryExtractionEnabled: (Boolean) -> Unit,
    onSetMemoryExtractionFromToolsEnabled: (Boolean) -> Unit,
    onSetMemoryExtractionModel: (Uuid) -> Unit,
    embeddingModelId: Uuid,
    onSetEmbeddingModel: (Uuid) -> Unit,
    /** The model meaning search runs on, or null when none can (keyword-only recall). */
    activeEmbeddingModel: String?,
    /** The last embedding call's error, or null while calls work. */
    embeddingFailure: String?,
    reindexResult: AssistantDetailVM.ReindexResult?,
    onReindexMemories: () -> Unit,
    memoryStats: AssistantDetailVM.MemoryStats,
    memoryQuery: String,
    searchTruncated: Boolean,
    memoryScopeIsGlobal: Boolean,
    selectedMemoryIds: Set<Int>,
    memorySourceTitles: Map<Int, String>,
    onSetMemoryQuery: (String) -> Unit,
    onToggleMemoryScope: () -> Unit,
    onToggleMemorySelection: (Int) -> Unit,
    onClearMemorySelection: () -> Unit,
    onDeleteSelectedMemories: () -> Unit,
    memoryDeleteResult: Pair<Int, Int>?,
    onClearDeleteResult: () -> Unit,
    memoryCleanupResult: MemoryConsolidationOutcome?,
    memoryCleanupRunning: Boolean,
    onCleanupMemories: () -> Unit,
    conflicts: List<SuspectedConflict>?,
    conflictScanFailed: Boolean,
    reviewCandidates: List<AssistantMemory>,
    onMarkReviewed: (Int) -> Unit,
    snackbarHostState: SnackbarHostState,
    onUndoDelete: (AssistantMemory) -> Unit,
    onCheckConflicts: () -> Unit,
    onDismissConflicts: () -> Unit,
    onResolveConflict: (AssistantMemory, AssistantMemory) -> Unit,
    onClearCleanupResult: () -> Unit,
    onPinMemory: (AssistantMemory) -> Unit,
    userProfile: AssistantMemory?,
    profileRefreshing: Boolean,
    onSaveProfile: (String) -> Unit,
    onRefreshProfile: () -> Unit,
    onOpenRecentlyDeleted: () -> Unit,
    /** Memory plan Batch 2 - the learning switches, Places and "How well Axon knows you". */
    learningSection: @Composable () -> Unit,
    /** The memory settings sheet, opened by the gear in the header. */
    settingsOpen: Boolean,
    onCloseSettings: () -> Unit,
) {
    var selectionMode by remember { mutableStateOf(false) }
    // Memory plan 1.7 - "This is wrong" opens the same editor; saving it records the old text as
    // contradicted by him before his fix replaces it.
    var correctingMemory by remember { mutableStateOf<AssistantMemory?>(null) }
    val memoryDialogState = useEditState<AssistantMemory> {
        val correcting = correctingMemory?.takeIf { old -> old.id == it.id }
        if (it.id == 0) {
            onAddMemory(it)
        } else if (memories.firstOrNull { m -> m.id == it.id }?.content != it.content) {
            // Skip no-op saves: an unchanged edit appended a
            // revision, bumped recency and re-embedded for nothing (the recall sheet
            // already guarded this; the dialog did not).
            if (correcting != null) onCorrectMemory(correcting, it) else onUpdateMemory(it)
        }
    }
    // Closing the editor in any way ends a correction, so a later plain edit stays an edit.
    LaunchedEffect(memoryDialogState.isEditing) {
        if (!memoryDialogState.isEditing) correctingMemory = null
    }
    var pendingDeleteMemory by remember { mutableStateOf<AssistantMemory?>(null) }

    // Memory SOTA program - detail sheet target (value + revision trail).
    var detailMemory by remember { mutableStateOf<AssistantMemory?>(null) }
    var confirmBulkDelete by remember { mutableStateOf(false) }
    var confirmCleanup by remember { mutableStateOf(false) }
    // Inline profile editor (null = closed).
    var profileEdit by remember { mutableStateOf<String?>(null) }

    // Memory round - display order: pinned always lead, then the user sort (recent vs
    // most used); an active search keeps the relevance order the VM returned.
    var sortByUsage by remember { mutableStateOf(false) }
    // Memory SOTA program (v41) - tag browsing: chips filter the list; null = all.
    var activeTag by remember { mutableStateOf<String?>(null) }
    val allTags = remember(memories) {
        memories.flatMap { it.tags?.split(',') ?: emptyList() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }
    val displayedMemories = remember(memories, sortByUsage, memoryQuery, activeTag) {
        val (pinned, rest) = memories.partition { it.pinned }
        val ordered = if (!sortByUsage || memoryQuery.isNotBlank()) {
            rest
        } else {
            // L7-F8 - the label promises "most used"; usedCount is the usage count,
            // with recency only as the tiebreak.
            rest.sortedWith(
                compareByDescending<AssistantMemory> { it.usedCount }
                    .thenByDescending { it.lastUsedAt ?: 0L }
            )
        }
        val filtered = activeTag?.let { tag ->
            (pinned + ordered).filter { memory ->
                memory.tags?.split(',')?.any { it.trim() == tag } == true
            }
        } ?: (pinned + ordered)
        filtered
    }

    val scope = rememberCoroutineScope()
    val undoDeletedText = stringResource(R.string.memory_undo_deleted)
    val undoActionText = stringResource(R.string.memory_undo_action)
    val cleanupToast = LocalContext.current
    val cleanupResources = androidx.compose.ui.platform.LocalResources.current
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    LaunchedEffect(memoryCleanupResult) {
        val outcome = memoryCleanupResult ?: return@LaunchedEffect
        val message = when (outcome) {
            is MemoryConsolidationOutcome.Merged ->
                cleanupToast.getString(R.string.memory_cleanup_result, outcome.count)

            MemoryConsolidationOutcome.NoCandidates ->
                cleanupToast.getString(R.string.memory_cleanup_none)

            MemoryConsolidationOutcome.Unavailable ->
                cleanupToast.getString(R.string.memory_cleanup_unavailable)
        }
        toaster.show(message)
        onClearCleanupResult()
    }

    // L7-F9 - bulk delete reports both halves: how many went and how many failed.
    LaunchedEffect(memoryDeleteResult) {
        val (deleted, failed) = memoryDeleteResult ?: return@LaunchedEffect
        toaster.show(
            if (failed == 0) {
                cleanupToast.getString(R.string.memory_bulk_deleted, deleted)
            } else {
                cleanupResources.getQuantityString(R.plurals.memory_bulk_delete_failed, failed, failed)
            },
        )
        onClearDeleteResult()
    }

    var showTimeReminderIntervalDialog by remember(assistant.id) { mutableStateOf(false) }
    var timeReminderIntervalInput by remember(assistant.id) { mutableStateOf("") }

    if (showTimeReminderIntervalDialog) {
        val interval = timeReminderIntervalInput.toIntOrNull()?.takeIf { it > 0 }
        AlertDialog(
            onDismissRequest = { showTimeReminderIntervalDialog = false },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.assistant_page_time_reminder_interval)) },
            text = {
                TextField(
                    value = timeReminderIntervalInput,
                    onValueChange = { timeReminderIntervalInput = it },
                    label = { Text(stringResource(R.string.assistant_page_time_reminder_interval_label)) },
                    supportingText = { Text(stringResource(R.string.assistant_page_time_reminder_interval_hint)) },
                    isError = interval == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    enabled = interval != null,
                    onClick = {
                        interval?.let {
                            onUpdateAssistant(assistant.copy(timeReminderIntervalMinutes = it))
                        }
                        showTimeReminderIntervalDialog = false
                    },
                ) {
                    Text(stringResource(R.string.assistant_page_save))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showTimeReminderIntervalDialog = false }) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            },
        )
    }

    // Profile editor: a manual write wins; the daily synthesis refines
    // this same text (it is fed back in as input, not overwritten).
    profileEdit?.let { draft ->
        AlertDialog(
            onDismissRequest = { profileEdit = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.assistant_page_user_profile)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextField(
                        value = draft,
                        onValueChange = { profileEdit = it.take(USER_PROFILE_MAX_CHARS) },
                        minLines = 6,
                        maxLines = 12,
                        supportingText = { Text("${draft.length} / $USER_PROFILE_MAX_CHARS") },
                    )
                    Text(
                        text = stringResource(R.string.assistant_page_user_profile_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                AppPrimaryButton(onClick = { onSaveProfile(draft); profileEdit = null }) {
                    Text(stringResource(R.string.assistant_page_save))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { profileEdit = null }) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            },
        )
    }

    // 记忆对话框
    memoryDialogState.EditStateContent { memory, update ->
        AlertDialog(
            onDismissRequest = {
                memoryDialogState.dismiss()
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = {
                Text(stringResource(R.string.assistant_page_manage_memory_title))
            },
            text = {
                TextField(
                    value = memory.content,
                    onValueChange = {
                        // Same write cap the repository and the memory tool
                        // schema enforce; the counter below makes the limit visible.
                        update(memory.copy(content = it.take(MemoryRepository.MAX_MEMORY_CONTENT_CHARS)))
                    },
                    label = {
                        Text(stringResource(R.string.assistant_page_manage_memory_title))
                    },
                    supportingText = {
                        Text("${memory.content.length} / ${MemoryRepository.MAX_MEMORY_CONTENT_CHARS}")
                    },
                    minLines = 2,
                    maxLines = 8
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        memoryDialogState.confirm()
                    },
                    // Blank memories are rejected at the repository layer too.
                    enabled = memory.content.isNotBlank(),
                ) {
                    Text(stringResource(R.string.assistant_page_save))
                }
            },
            dismissButton = {
                AppQuietButton(
                    onClick = {
                        memoryDialogState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            }
        )
    }

    // Memory settings live behind the gear in the header: the page opens on the memories.
    if (settingsOpen) {
        AppBottomSheet(onDismissRequest = onCloseSettings) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.memory_settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                AppCardGroup {
                    row(
                        title = R.string.assistant_page_memory,
                        subtitle = R.string.assistant_page_memory_desc,
                        checked = assistant.enableMemory,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(enableMemory = it)) },
                    )
                    row(
                        title = R.string.assistant_page_global_memory,
                        subtitle = R.string.assistant_page_global_memory_desc,
                        checked = assistant.useGlobalMemory,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(useGlobalMemory = it)) },
                        enabled = assistant.enableMemory,
                    )
                    row(
                        title = R.string.assistant_page_memory_extraction,
                        subtitle = R.string.assistant_page_memory_extraction_desc,
                        checked = memoryExtractionEnabled,
                        onCheckedChange = { onSetMemoryExtractionEnabled(it) },
                    )
                    row(
                        title = R.string.assistant_page_memory_extraction_tools,
                        subtitle = R.string.assistant_page_memory_extraction_tools_desc,
                        checked = memoryExtractionFromToolsEnabled,
                        onCheckedChange = { onSetMemoryExtractionFromToolsEnabled(it) },
                        enabled = memoryExtractionEnabled,
                    )
                    row(
                        title = R.string.assistant_page_memory_relevance_check,
                        subtitle = R.string.assistant_page_memory_relevance_check_desc,
                        checked = memoryRelevanceCheck,
                        onCheckedChange = { onSetMemoryRelevanceCheck(it) },
                        enabled = assistant.enableMemory,
                    )
                    row(
                        title = R.string.assistant_page_memory_insights,
                        subtitle = R.string.assistant_page_memory_insights_desc,
                        checked = memoryInsightsEnabled,
                        onCheckedChange = { onSetMemoryInsightsEnabled(it) },
                        enabled = memoryExtractionEnabled,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.assistant_page_memory_extraction_model)) },
                        supportingContent = {
                            Text(stringResource(R.string.assistant_page_memory_extraction_model_desc))
                        },
                        trailingContent = {
                            ModelSelector(
                                modelId = memoryExtractionModelId,
                                providers = providers,
                                type = ModelType.CHAT,
                                onSelect = { onSetMemoryExtractionModel(it.id) },
                            )
                        }
                    )
                    // Wire-up round - semantic recall: embedding model + one-tap backfill for rows
                    // written before the model was configured.
                    item(
                        headlineContent = { Text(stringResource(R.string.assistant_page_memory_embedding_model)) },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.assistant_page_memory_embedding_model_desc))
                                // Recall used to drop to keywords with nothing saying so.
                                Text(
                                    text = when {
                                        activeEmbeddingModel == null ->
                                            stringResource(R.string.assistant_page_memory_meaning_search_off)

                                        embeddingFailure != null ->
                                            stringResource(R.string.assistant_page_memory_meaning_search_failing, embeddingFailure)

                                        else -> stringResource(R.string.assistant_page_memory_meaning_search_on, activeEmbeddingModel)
                                    },
                                    color = if (activeEmbeddingModel == null || embeddingFailure != null) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        },
                        trailingContent = {
                            ModelSelector(
                                modelId = embeddingModelId,
                                providers = providers,
                                type = ModelType.EMBEDDING,
                                onSelect = { onSetEmbeddingModel(it.id) },
                            )
                        }
                    )
                    item(
                        onClick = onReindexMemories,
                        headlineContent = { Text(stringResource(R.string.assistant_page_memory_reindex)) },
                        supportingContent = {
                            Text(
                                text = when (val result = reindexResult) {
                                    is AssistantDetailVM.ReindexResult.Indexed ->
                                        stringResource(R.string.assistant_page_memory_reindex_result, result.stored)

                                    AssistantDetailVM.ReindexResult.NothingToDo ->
                                        stringResource(R.string.assistant_page_memory_reindex_nothing)

                                    AssistantDetailVM.ReindexResult.NoModel ->
                                        stringResource(R.string.assistant_page_memory_reindex_no_model)

                                    AssistantDetailVM.ReindexResult.Failed ->
                                        stringResource(R.string.assistant_page_memory_reindex_failed)

                                    null -> stringResource(R.string.assistant_page_memory_reindex_desc)
                                }
                            )
                        },
                    )
                    row(
                        title = R.string.assistant_page_recent_chats,
                        subtitle = R.string.assistant_page_recent_chats_desc,
                        checked = assistant.enableRecentChatsReference,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(enableRecentChatsReference = it)) },
                    )
                }
                learningSection()
                val intervalValue = stringResource(
                    R.string.assistant_page_time_reminder_interval_value,
                    assistant.timeReminderIntervalMinutes,
                )
                AppCardGroup {
                    row(
                        title = R.string.assistant_page_time_reminder,
                        subtitle = R.string.assistant_page_time_reminder_desc,
                        checked = assistant.enableTimeReminder,
                        onCheckedChange = { onUpdateAssistant(assistant.copy(enableTimeReminder = it)) },
                    )
                    if (assistant.enableTimeReminder) {
                        row(
                            title = R.string.assistant_page_time_reminder_interval,
                            subtitle = R.string.assistant_page_time_reminder_interval_desc,
                            status = intervalValue,
                            onClick = {
                                timeReminderIntervalInput = assistant.timeReminderIntervalMinutes.toString()
                                showTimeReminderIntervalDialog = true
                            },
                        )
                    }
                }
            }
        }
    }

    // The padding sits inside the list, so the content scrolls under the bars.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = innerPadding + PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // The "About the user" core profile: tap to edit, refresh on demand.
        if (assistant.enableMemory) {
            item(key = "profile") {
                AppCardGroup(modifier = appItemMotion()) {
                    item(
                        onClick = { profileEdit = userProfile?.content ?: "" },
                        headlineContent = { Text(stringResource(R.string.assistant_page_user_profile)) },
                        supportingContent = {
                            Text(
                                text = userProfile?.content?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.assistant_page_user_profile_empty),
                            )
                        },
                        trailingContent = {
                            if (profileRefreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                IconButton(onClick = onRefreshProfile) {
                                    Icon(
                                        imageVector = HugeIcons.Refresh01,
                                        contentDescription = stringResource(R.string.assistant_page_user_profile_refresh),
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }

        item(key = "tools") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.assistant_page_memory_stats,
                        memoryStats.count,
                        memoryStats.approxTokens,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AppSpacing.l),
                )
                // Memory SOTA program - the action row gets its own line. The rarer tools (clean up,
                // conflicts, recently deleted) sit in one labelled menu instead of unlabelled icons.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selectionMode) {
                        AppQuietButton(
                            onClick = { confirmBulkDelete = true },
                            enabled = selectedMemoryIds.isNotEmpty(),
                            contentColor = MaterialTheme.colorScheme.error,
                        ) {
                            Text(stringResource(R.string.assistant_page_memory_delete_selected))
                        }
                        AppQuietButton(
                            onClick = {
                                selectionMode = false
                                onClearMemorySelection()
                            }
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                    } else {
                        AppQuietButton(onClick = { selectionMode = true }) {
                            Text(stringResource(R.string.assistant_page_memory_select))
                        }
                        AppQuietButton(onClick = { sortByUsage = !sortByUsage }) {
                            Text(
                                stringResource(
                                    if (sortByUsage) R.string.memory_sort_used else R.string.memory_sort_recent
                                )
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        Box {
                            var toolsMenu by remember { mutableStateOf(false) }
                            IconButton(onClick = { toolsMenu = true }) {
                                Icon(
                                    imageVector = HugeIcons.MoreHorizontal,
                                    contentDescription = stringResource(R.string.accessibility_more_options),
                                )
                            }
                            AppDropdownMenu(expanded = toolsMenu, onDismissRequest = { toolsMenu = false }) {
                                AppMenuItem(
                                    text = { Text(stringResource(R.string.memory_cleanup)) },
                                    leadingIcon = { Icon(HugeIcons.MagicWand01, contentDescription = null) },
                                    enabled = !memoryCleanupRunning,
                                    onClick = {
                                        toolsMenu = false
                                        confirmCleanup = true
                                    },
                                )
                                AppMenuItem(
                                    text = { Text(stringResource(R.string.memory_conflicts_check)) },
                                    leadingIcon = { Icon(HugeIcons.Alert02, contentDescription = null) },
                                    onClick = {
                                        toolsMenu = false
                                        onCheckConflicts()
                                    },
                                )
                                AppMenuItem(
                                    text = { Text(stringResource(R.string.memory_recently_deleted)) },
                                    leadingIcon = { Icon(HugeIcons.Delete02, contentDescription = null) },
                                    onClick = {
                                        toolsMenu = false
                                        onOpenRecentlyDeleted()
                                    },
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                memoryDialogState.open(AssistantMemory(0, ""))
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Add01,
                                contentDescription = stringResource(R.string.assistant_page_memory_new),
                            )
                        }
                    }
                }

                AppTextField(
                    value = memoryQuery,
                    onValueChange = onSetMemoryQuery,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.assistant_page_memory_search)) },
                    singleLine = true,
                )

                if (searchTruncated) {
                    // Semantic search caps at SEMANTIC_SEARCH_LIMIT; say so.
                    Text(
                        text = stringResource(
                            R.string.assistant_page_memory_search_capped,
                            MemoryRepository.SEMANTIC_SEARCH_LIMIT,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppQuietButton(onClick = onToggleMemoryScope) {
                        Text(
                            stringResource(
                                if (memoryScopeIsGlobal) {
                                    R.string.assistant_page_memory_scope_global
                                } else {
                                    R.string.assistant_page_memory_scope_assistant
                                }
                            )
                        )
                    }
                    // Memory SOTA program - what changed lately (new vs updated in the last week).
                    val digest = remember(memories) { memoryChangeDigest(memories, System.currentTimeMillis()) }
                    if (digest.first > 0 || digest.second > 0) {
                        Text(
                            text = stringResource(R.string.memory_digest_week, digest.first, digest.second),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // Memory SOTA program (v41) - tag filter chips (single-select; tap again clears).
                if (allTags.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        allTags.forEach { tag ->
                            AppFilterChip(
                                selected = activeTag == tag,
                                onClick = { activeTag = if (activeTag == tag) null else tag },
                                label = { Text(tag) },
                            )
                        }
                    }
                }
            }
        }

        // Memory SOTA program - review queue: rows that are old, were never served, and
        // are not pinned. "Keep" acknowledges (snoozes); nothing is ever auto-deleted.
        if (reviewCandidates.isNotEmpty()) {
            item(key = "review-title") {
                Text(
                    text = stringResource(R.string.memory_review_title, reviewCandidates.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = appItemMotion().padding(horizontal = AppSpacing.l),
                )
            }
            items(reviewCandidates, key = { "review-${it.id}" }) { memory ->
                MemoryReviewRow(
                    memory = memory,
                    onKeep = { onMarkReviewed(memory.id) },
                    onEdit = { memoryDialogState.open(memory) },
                    onForget = { pendingDeleteMemory = memory },
                    modifier = appItemMotion(),
                )
            }
            item(key = "review-desc") {
                Text(
                    text = stringResource(R.string.memory_review_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = appItemMotion().padding(horizontal = AppSpacing.l),
                )
            }
        }

        if (displayedMemories.isNotEmpty()) {
            item(key = "list-hint") {
                Text(
                    text = stringResource(R.string.memory_list_hint),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = appItemMotion().padding(horizontal = AppSpacing.l),
                )
            }
        }
        items(displayedMemories, key = { it.id }) { memory ->
            MemoryItem(
                memory = memory,
                selectionMode = selectionMode,
                selected = memory.id in selectedMemoryIds,
                sourceTitle = memorySourceTitles[memory.id],
                onToggleSelection = { onToggleMemorySelection(memory.id) },
                onOpenDetail = { detailMemory = memory },
                onEditMemory = {
                    memoryDialogState.open(it)
                },
                onDeleteMemory = {
                    pendingDeleteMemory = it
                },
                onPinMemory = { onPinMemory(it) },
                modifier = appItemMotion(),
            )
        }
    }

    AppConfirmDialog(
        show = confirmCleanup,
        title = stringResource(R.string.memory_cleanup_confirm_title),
        confirmText = stringResource(R.string.memory_cleanup_confirm_action),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmCleanup = false
            onCleanupMemories()
        },
        onDismiss = { confirmCleanup = false },
        destructive = true,
        text = { Text(stringResource(R.string.memory_cleanup_confirm_body)) },
    )

    AppConfirmDialog(
        show = confirmBulkDelete,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            onDeleteSelectedMemories()
            confirmBulkDelete = false
        },
        onDismiss = { confirmBulkDelete = false },
        destructive = true,
        text = {
            Text(stringResource(R.string.memory_bulk_delete_confirm, selectedMemoryIds.size))
        }
    )

    AppConfirmDialog(
        show = pendingDeleteMemory != null,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            val deleted = pendingDeleteMemory
            pendingDeleteMemory = null
            deleted?.let { memory ->
                onDeleteMemory(memory)
                // Memory SOTA program - undo: the row AND its revision trail come back.
                scope.launch {
                    val result = snackbarHostState.showSnackbar(
                        message = undoDeletedText,
                        actionLabel = undoActionText,
                        duration = SnackbarDuration.Short,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        onUndoDelete(memory)
                    }
                }
            }
        },
        onDismiss = { pendingDeleteMemory = null },
        destructive = true,
        text = {
            Text(
                text = pendingDeleteMemory?.content.orEmpty(),
                maxLines = 8,
                overflow = TextOverflow.Ellipsis
            )
        }
    )

    // Memory SOTA program - the detail sheet: value, metadata, and the revision trail.
    detailMemory?.let { target ->
        MemoryDetailSheet(
            memory = target,
            onDismiss = { detailMemory = null },
            onEdit = {
                detailMemory = null
                memoryDialogState.open(it)
            },
            onForget = {
                detailMemory = null
                pendingDeleteMemory = it
            },
            onPin = onPinMemory,
            onWrong = {
                detailMemory = null
                correctingMemory = it
                memoryDialogState.open(it)
            },
        )
    }

    // Memory SOTA program - suspected-conflict review. Both resolutions keep the losing
    // text: it lands in the surviving row's revision trail (reason "conflict").
    conflicts?.let { pairs ->
        AlertDialog(
            onDismissRequest = onDismissConflicts,
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.memory_conflicts_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (pairs.isEmpty()) {
                        // A failed scan is not "no conflicts".
                        Text(
                            stringResource(
                                if (conflictScanFailed) R.string.memory_conflicts_scan_failed
                                else R.string.memory_conflicts_none,
                            )
                        )
                    } else {
                        pairs.forEach { pair ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = pair.older.content,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    text = pair.newer.content,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    // Small text: the accent text colour reads where primary would not.
                                    color = MaterialTheme.appSurfaces.onAccentContainer,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AppQuietButton(
                                        onClick = { onResolveConflict(pair.older, pair.newer) }
                                    ) {
                                        Text(stringResource(R.string.memory_conflicts_keep_newer))
                                    }
                                    AppQuietButton(
                                        onClick = { onResolveConflict(pair.newer, pair.older) }
                                    ) {
                                        Text(stringResource(R.string.memory_conflicts_keep_older))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                AppQuietButton(onClick = onDismissConflicts) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * Memory SOTA program - one review-queue row: old, never-served memory with Keep / Edit /
 * Forget. Keep only acknowledges (the 90-day snooze); it never mutates the content.
 */
@Composable
private fun MemoryReviewRow(
    memory: AssistantMemory,
    onKeep: () -> Unit,
    onEdit: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = memory.content,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AppQuietButton(onClick = onKeep) {
                    Text(stringResource(R.string.memory_review_keep))
                }
                AppQuietButton(onClick = onEdit) {
                    Text(stringResource(R.string.memory_detail_edit))
                }
                AppQuietButton(onClick = onForget) {
                    Text(stringResource(R.string.memory_recall_forget))
                }
            }
        }
    }
}

/**
 * "3 h ago" style label for a timestamp; null when there is nothing to show. Uses the
 * shared localized formatter plus a month band past its day range, so ages read in the
 * user's language instead of hardcoded English.
 */
@Composable
internal fun relativeAge(timestamp: Long?): String? {
    val ts = timestamp ?: return null
    val now = System.currentTimeMillis()
    val days = (now - ts).coerceAtLeast(0L) / 86_400_000L
    if (days >= 30L) return stringResource(R.string.relative_time_months_ago, days / 30L)
    return formatRelativeAgo(
        thenMs = ts,
        nowMs = now,
        strings = RelativeTimeStrings(
            justNow = stringResource(R.string.relative_time_just_now),
            secondsAgo = stringResource(R.string.relative_time_seconds_ago),
            minutesAgo = stringResource(R.string.relative_time_minutes_ago),
            hoursAgo = stringResource(R.string.relative_time_hours_ago),
            daysAgo = stringResource(R.string.relative_time_days_ago),
        ),
    )
}

/**
 * A memory as he would read it: the full-width text, and one grey line with when, where from and
 * how often it was used. Tap opens "How I know"; press and hold opens Pin, Edit and Forget, so the
 * list is not a column of trash cans. In selection mode a round check leads the row.
 */
@Composable
private fun MemoryItem(
    memory: AssistantMemory,
    selectionMode: Boolean,
    selected: Boolean,
    sourceTitle: String?,
    onToggleSelection: () -> Unit,
    onOpenDetail: () -> Unit,
    onEditMemory: (AssistantMemory) -> Unit,
    onDeleteMemory: (AssistantMemory) -> Unit,
    onPinMemory: (AssistantMemory) -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.large
    val surfaces = MaterialTheme.appSurfaces
    Box(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .softShadow(shape)
                .clip(shape)
                .background(if (selected) surfaces.accentContainer else surfaces.card)
                .combinedClickable(
                    onClickLabel = if (selectionMode) null else stringResource(R.string.memory_detail_title),
                    onLongClickLabel = if (selectionMode) null else stringResource(R.string.accessibility_more_options),
                    // The long press buzzes on its own (combinedClickable's haptic).
                    onLongClick = if (selectionMode) null else { { menu = true } },
                    // Memory SOTA program - tap opens the detail sheet (value + trail).
                    onClick = if (selectionMode) onToggleSelection else onOpenDetail,
                )
                .padding(start = if (selectionMode) 4.dp else 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                AppCheck(checked = selected, onCheckedChange = { onToggleSelection() })
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = memory.content,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (selected) surfaces.onAccentContainer else MaterialTheme.colorScheme.onSurface,
                )
                // Phase 9.6 - provenance row: "learned X ago · from <title>".
                val age = relativeAge(memory.updatedAt ?: memory.createdAt)
                val provenance = when {
                    sourceTitle != null -> stringResource(R.string.memory_detail_source, sourceTitle)
                    memory.sourceConversationId != null -> stringResource(R.string.memory_item_from_conversation)
                    else -> null
                }
                // Memory round - usage surface: "used ×N · last used X ago".
                val usage = memory.usedCount.takeIf { it > 0 }?.let { count ->
                    buildString {
                        append(stringResource(R.string.memory_used_count, count))
                        memory.lastUsedAt?.let { at ->
                            append(" · ")
                            append(stringResource(R.string.memory_last_used, relativeAge(at).orEmpty()))
                        }
                    }
                }
                val meta = listOfNotNull(age, provenance, usage).joinToString(" · ")
                if (meta.isNotEmpty() || memory.pinned) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (memory.pinned) {
                            Icon(
                                imageVector = HugeIcons.Pin,
                                contentDescription = stringResource(R.string.memory_unpin_short),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        AppDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            AppMenuItem(
                text = {
                    Text(stringResource(if (memory.pinned) R.string.memory_unpin_short else R.string.memory_pin_short))
                },
                leadingIcon = { Icon(if (memory.pinned) HugeIcons.PinOff else HugeIcons.Pin, contentDescription = null) },
                onClick = {
                    menu = false
                    onPinMemory(memory)
                },
            )
            AppMenuItem(
                text = { Text(stringResource(R.string.memory_detail_edit)) },
                leadingIcon = { Icon(HugeIcons.PencilEdit01, contentDescription = null) },
                onClick = {
                    menu = false
                    onEditMemory(memory)
                },
            )
            AppMenuItem(
                text = { Text(stringResource(R.string.memory_recall_forget)) },
                leadingIcon = { Icon(HugeIcons.Delete01, contentDescription = null) },
                destructive = true,
                onClick = {
                    menu = false
                    onDeleteMemory(memory)
                },
            )
        }
    }
}

/** "Recently deleted": every memory removed in the last 30 days, each with Restore. */
@Composable
private fun RecentlyDeletedSheet(
    rows: List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>?,
    onRestore: (me.rerere.rikkahub.data.db.entity.MemoryTrashEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    me.rerere.rikkahub.ui.components.ui.AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.memory_recently_deleted), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.memory_recently_deleted_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                rows == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.LoadingIndicator()
                }
                rows.isEmpty() -> Text(
                    stringResource(R.string.memory_recently_deleted_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
                else -> androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(rows.size, key = { rows[it].id }) { index ->
                        val row = rows[index]
                        AppCard(modifier = Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(row.content, style = MaterialTheme.typography.bodyMedium)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = trashReasonLabel(row.reason) + " · " +
                                            android.text.format.DateUtils.getRelativeTimeSpanString(row.deletedAt),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AppQuietButton(onClick = { onRestore(row) }) {
                                        Text(stringResource(R.string.memory_restore))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun trashReasonLabel(wire: String): String =
    when (me.rerere.rikkahub.data.db.entity.MemoryTrashReason.of(wire)) {
        me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED -> stringResource(R.string.memory_trash_reason_deleted)
        me.rerere.rikkahub.data.db.entity.MemoryTrashReason.MERGED -> stringResource(R.string.memory_trash_reason_merged)
        me.rerere.rikkahub.data.db.entity.MemoryTrashReason.CONFLICT -> stringResource(R.string.memory_trash_reason_conflict)
        me.rerere.rikkahub.data.db.entity.MemoryTrashReason.WIPED -> stringResource(R.string.memory_trash_reason_wiped)
    }
