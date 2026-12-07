package me.rerere.rikkahub.ui.pages.search

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sorting01
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.foundation.combinedClickable
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.files.FileHit
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.runs.agentRunKindLabel
import me.rerere.rikkahub.ui.pages.runs.agentRunStatusLabel
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.summariseSchedule
import me.rerere.rikkahub.ui.utils.openFileExternally
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import me.rerere.rikkahub.ui.components.ui.AppSegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.dao.ArtifactSummary
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.artifact.openArtifactViewer
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog

@Composable
fun SearchPage(initialQuery: String = "", vm: SearchVM = koinViewModel()) {
    val navController = LocalNavController.current
    val focusRequester = remember { FocusRequester() }
    var showRebuildDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        // Opened from the sidebar with words already typed: search them straight away.
        if (initialQuery.isNotBlank() && vm.searchQuery.isBlank()) {
            vm.onQueryChange(initialQuery)
            vm.search()
        }
        focusRequester.requestFocus()
    }

    AppConfirmDialog(
        show = showRebuildDialog,
        title = stringResource(R.string.search_page_rebuild_index),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showRebuildDialog = false
            vm.rebuildIndex()
        },
        onDismiss = { showRebuildDialog = false },
        text = { Text(stringResource(R.string.search_page_rebuild_index_desc)) },
    )

    AppPage(
        title = stringResource(R.string.search_page_title),
        actions = {
            SortMenuButton(
                current = vm.sortOrder,
                onSortChange = { vm.onSortChange(it) },
            )
            IconButton(
                onClick = { showRebuildDialog = true },
                enabled = !vm.isRebuilding,
            ) {
                Icon(
                    HugeIcons.Refresh01,
                    contentDescription = stringResource(R.string.search_page_rebuild_button)
                )
            }
        },
    ) { contentPadding ->
        // The column takes only the top of the padding: the chips scroll edge to edge and the
        // result list keeps the sides and the bottom inside, so its last rows clear the keyboard.
        val sides = contentPadding.only(start = true, end = true)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding.only(top = true))
        ) {
            AppTextField(
                value = vm.searchQuery,
                onValueChange = { vm.onQueryChange(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(sides)
                    .padding(vertical = 8.dp)
                    .focusRequester(focusRequester),
                placeholder = { Text(stringResource(R.string.search_page_placeholder)) },
                shape = RoundedCornerShape(50),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = { vm.search() }
                ),
            )

            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(sides)
                    .padding(bottom = 8.dp),
            ) {
                MessageSearchScope.entries.forEachIndexed { index, scope ->
                    AppSegmentedButton(
                        selected = vm.searchScope == scope,
                        onClick = { vm.onScopeChange(scope) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = MessageSearchScope.entries.size,
                        ),
                    ) {
                        Text(
                            stringResource(
                                when (scope) {
                                    MessageSearchScope.CURRENT_ASSISTANT -> R.string.search_page_scope_current_assistant
                                    MessageSearchScope.ALL_ASSISTANTS -> R.string.search_page_scope_all_assistants
                                }
                            )
                        )
                    }
                }
            }

            // SOTA round - unified surface: which result kinds to show (scrollable chips).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(sides)
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SearchResultKind.entries.forEach { kind ->
                    AppFilterChip(
                        selected = vm.resultKind == kind,
                        onClick = { vm.onResultKindChange(kind) },
                        label = {
                            Text(
                                stringResource(
                                    when (kind) {
                                        SearchResultKind.ALL -> R.string.search_kind_all
                                        SearchResultKind.MESSAGES -> R.string.search_kind_messages
                                        SearchResultKind.MEMORIES -> R.string.search_kind_memories
                                        SearchResultKind.CHATS -> R.string.search_kind_chats
                                        SearchResultKind.SKILLS -> R.string.search_kind_skills
                                        SearchResultKind.JOBS -> R.string.search_kind_jobs
                                        SearchResultKind.RUNS -> R.string.search_kind_runs
                                        SearchResultKind.FILES -> R.string.search_kind_files
                                        SearchResultKind.ARTIFACTS -> R.string.search_kind_artifacts
                                    }
                                )
                            )
                        },
                    )
                }
            }

            // Hoisted for the memories arm's navigation target (composable context).
            val searchSettings = LocalSettings.current
            // Brief round - files arm needs context + a way to tell the user.
            val fileOpenContext = LocalContext.current
            val scope = rememberCoroutineScope()
            val toaster = LocalToaster.current
            val clipboard = LocalClipboardManager.current
            val filesLongPressLabel = stringResource(R.string.search_files_long_press_copy)
            val fileOpenFailedLabel = stringResource(R.string.search_file_open_failed)

            Box(modifier = Modifier.weight(1f)) {
                if (vm.isLoading || vm.isRebuilding) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                when {
                    vm.isRebuilding -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            val (current, total) = vm.rebuildProgress
                            Text(
                                text = if (total > 0) stringResource(
                                    R.string.search_page_rebuilding,
                                    current,
                                    total
                                ) else stringResource(R.string.search_page_rebuilding_simple),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    vm.searchQuery.isBlank() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.search_page_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    vm.results.isEmpty() && vm.memoryResults.isEmpty() &&
                        vm.chatResults.isEmpty() && vm.skillResults.isEmpty() &&
                        vm.jobResults.isEmpty() && vm.runResults.isEmpty() &&
                        vm.fileResults.isEmpty() && vm.artifactResults.isEmpty() && !vm.isLoading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.search_page_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            contentPadding = contentPadding.only(start = true, end = true, bottom = true) +
                                PaddingValues(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (vm.results.isNotEmpty()) {
                                item(key = "section-messages") {
                                    AppSectionHeader(stringResource(R.string.search_kind_messages))
                                }
                                items(vm.results, key = { "msg-${it.conversationId}-${it.messageId}" }) { result ->
                                    SearchResultItem(
                                        result = result,
                                        onClick = {
                                            navigateToChatPage(
                                                navController,
                                                chatId = Uuid.parse(result.conversationId),
                                                nodeId = Uuid.parse(result.nodeId),
                                            )
                                        }
                                    )
                                }
                            }
                            if (vm.memoryResults.isNotEmpty()) {
                                item(key = "section-memories") {
                                    AppSectionHeader(stringResource(R.string.search_kind_memories))
                                }
                                items(vm.memoryResults, key = { "mem-${it.id}" }) { memory ->
                                    MemoryResultItem(
                                        memory = memory,
                                        onClick = {
                                            navController.navigate(
                                                Screen.AssistantMemory(
                                                    id = searchSettings.getCurrentAssistant().id.toString()
                                                )
                                            )
                                        }
                                    )
                                }
                            }
                            if (vm.chatResults.isNotEmpty()) {
                                item(key = "section-chats") {
                                    AppSectionHeader(stringResource(R.string.search_kind_chats))
                                }
                                items(vm.chatResults, key = { "chat-${it.id}" }) { chat ->
                                    ChatResultItem(
                                        chat = chat,
                                        onClick = {
                                            navigateToChatPage(navController, chatId = Uuid.parse(chat.id))
                                        }
                                    )
                                }
                            }
                            if (vm.skillResults.isNotEmpty()) {
                                item(key = "section-skills") {
                                    AppSectionHeader(stringResource(R.string.search_kind_skills))
                                }
                                items(vm.skillResults, key = { "skill-${it.name}" }) { skill ->
                                    SkillResultItem(
                                        skill = skill,
                                        onClick = { navController.navigate(Screen.Skills) }
                                    )
                                }
                            }
                            if (vm.jobResults.isNotEmpty()) {
                                item(key = "section-jobs") {
                                    AppSectionHeader(stringResource(R.string.search_kind_jobs))
                                }
                                items(vm.jobResults, key = { "job-${it.id}" }) { job ->
                                    ScheduledJobResultItem(
                                        job = job,
                                        onClick = { navController.navigate(Screen.ScheduledJobDetail(job.id)) },
                                    )
                                }
                            }
                            if (vm.runResults.isNotEmpty()) {
                                item(key = "section-runs") {
                                    AppSectionHeader(stringResource(R.string.search_kind_runs))
                                }
                                items(vm.runResults, key = { "run-${it.id}" }) { run ->
                                    AgentRunResultItem(
                                        run = run,
                                        onClick = { navController.navigate(Screen.SettingAgentActivity) },
                                    )
                                }
                            }
                            if (vm.fileResults.isNotEmpty()) {
                                item(key = "section-files") {
                                    AppSectionHeader(stringResource(R.string.search_kind_files))
                                }
                                items(vm.fileResults, key = { "file-${it.path}" }) { hit ->
                                    FileResultItem(
                                        hit = hit,
                                        onOpen = {
                                            if (!openFileExternally(fileOpenContext, hit.path)) {
                                                toaster.show(message = fileOpenFailedLabel)
                                            }
                                        },
                                        onCopyPath = {
                                            clipboard.setText(AnnotatedString(hit.path))
                                            toaster.show(message = filesLongPressLabel)
                                        },
                                    )
                                }
                            }
                            if (vm.artifactResults.isNotEmpty()) {
                                item(key = "section-artifacts") {
                                    AppSectionHeader(stringResource(R.string.search_kind_artifacts))
                                }
                                items(vm.artifactResults, key = { "artifact-${it.id}" }) { hit ->
                                    ArtifactResultItem(
                                        artifact = hit,
                                        onClick = {
                                            scope.launch {
                                                val full = vm.artifactFor(hit.id) ?: return@launch
                                                openArtifactViewer(
                                                    context = fileOpenContext,
                                                    navigator = navController,
                                                    artifactId = hit.id,
                                                    kind = full.kind,
                                                    content = full.content,
                                                )
                                            }
                                        },
                                    )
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
private fun SortMenuButton(
    current: MessageSearchSort,
    onSortChange: (MessageSearchSort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                HugeIcons.Sorting01,
                contentDescription = stringResource(R.string.search_page_sort)
            )
        }
        AppDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            MessageSearchSort.entries.forEach { sort ->
                AppMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (sort) {
                                    MessageSearchSort.RELEVANCE -> R.string.search_page_sort_relevance
                                    MessageSearchSort.NEWEST_FIRST -> R.string.search_page_sort_newest
                                    MessageSearchSort.OLDEST_FIRST -> R.string.search_page_sort_oldest
                                }
                            )
                        )
                    },
                    leadingIcon = {
                        RadioButton(
                            selected = sort == current,
                            onClick = null,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSortChange(sort)
                    },
                )
            }
        }
    }
}

@Composable
private fun SearchResultItem(
    result: MessageSearchResult,
    onClick: () -> Unit,
) {
    val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
    val untitled = stringResource(R.string.search_page_untitled)
    val snippetText = buildAnnotatedString {
        val snippet = result.snippet
        var index = 0
        while (index < snippet.length) {
            val start = snippet.indexOf('[', index)
            if (start == -1) {
                append(snippet.substring(index))
                break
            }
            if (start > index) {
                append(snippet.substring(index, start))
            }
            val end = snippet.indexOf(']', start + 1)
            if (end == -1) {
                append(snippet.substring(start))
                break
            }
            val matched = snippet.substring(start + 1, end)
            withStyle(SpanStyle(background = highlightColor)) {
                append(matched)
            }
            index = end + 1
        }
    }
    val formattedTime = remember(result.updateAt) {
        result.updateAt.toLocalDateTime()
    }

    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = result.title.ifBlank { untitled },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (result.semanticOnly) {
                Text(
                    text = stringResource(R.string.search_page_semantic_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Text(
                text = snippetText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = formattedTime,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Artifacts arm - a saved document hit; opens the viewer like the gallery does. */
@Composable
private fun ArtifactResultItem(
    artifact: ArtifactSummary,
    onClick: () -> Unit,
) {
    val untitled = stringResource(R.string.artifact_untitled)
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = artifact.title.ifBlank { untitled },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = artifact.kind.uppercase() + " · " + artifact.source,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Brief round - jobs arm row: name + schedule summary; tap opens the job detail. */
@Composable
private fun ScheduledJobResultItem(
    job: ScheduledJobEntity,
    onClick: () -> Unit,
) {
    val schedule = summariseSchedule(job)
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = job.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = schedule,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Brief round - runs arm row: kind + status + domain/error; tap opens the activity board. */
@Composable
private fun AgentRunResultItem(
    run: AgentRun,
    onClick: () -> Unit,
) {
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${agentRunKindLabel(run.kind)} · ${agentRunStatusLabel(run.status)}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = run.lastError ?: run.domainId,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Brief round - files arm row: name + parent path; tap opens, long-press copies the path. */
@Composable
private fun FileResultItem(
    hit: FileHit,
    onOpen: () -> Unit,
    onCopyPath: () -> Unit,
) {
    val parent = remember(hit) { hit.path.substringBeforeLast('/', "") }
    // The tap target sits inside the card, so its ripple follows the corners.
    AppCard(contentPadding = PaddingValues(0.dp)) {
        Column(
            modifier = Modifier
                .combinedClickable(onClick = onOpen, onLongClick = onCopyPath)
                .padding(16.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = hit.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = parent,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** SOTA round - memories arm row. */
@Composable
private fun MemoryResultItem(
    memory: me.rerere.rikkahub.data.model.AssistantMemory,
    onClick: () -> Unit,
) {
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = memory.content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

/** SOTA round - chats arm row (title search, opens the conversation). */
@Composable
private fun ChatResultItem(
    chat: me.rerere.rikkahub.data.repository.LightConversationEntity,
    onClick: () -> Unit,
) {
    val untitled = stringResource(R.string.search_page_untitled)
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = chat.title.ifBlank { untitled },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = java.time.Instant.ofEpochMilli(chat.updateAt).toLocalDateTime(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** SOTA round - skills arm row (opens the skills screen). */
@Composable
private fun SkillResultItem(
    skill: me.rerere.rikkahub.data.files.SkillMetadata,
    onClick: () -> Unit,
) {
    AppCard(onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = skill.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (skill.description.isNotBlank()) {
                Text(
                    text = skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
    }
}
