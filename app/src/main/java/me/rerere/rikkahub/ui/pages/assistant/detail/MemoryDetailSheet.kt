package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Memory SOTA program - the memory detail sheet: the current value, its metadata, and the
 * revision trail (what this memory said before, when, and why it changed), with per-version
 * restore. Restore is append-only - the replaced current text lands in the trail too.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryDetailSheet(
    memory: AssistantMemory,
    onDismiss: () -> Unit,
    onEdit: (AssistantMemory) -> Unit,
    onForget: (AssistantMemory) -> Unit,
    onPin: (AssistantMemory) -> Unit,
    /** "This is wrong": open the edit flow; saving it records the old text as contradicted. */
    onWrong: (AssistantMemory) -> Unit,
) {
    val memoryRepository = koinInject<MemoryRepository>()
    val conversationRepository = koinInject<ConversationRepository>()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    var live by remember(memory.id) { mutableStateOf(memory) }
    var revisions by remember(memory.id) { mutableStateOf<List<MemoryRevisionEntity>?>(null) }
    var entities by remember(memory.id) { mutableStateOf<List<MemoryEntityRow>>(emptyList()) }
    var sourceTitle by remember(memory.id) { mutableStateOf<String?>(null) }
    var belief by remember(memory.id) { mutableStateOf<BeliefDetail?>(null) }

    fun reload() {
        scope.launch {
            revisions = runCatching { memoryRepository.revisionsFor(memory.id) }
                .getOrDefault(emptyList())
            entities = runCatching { memoryRepository.entitiesForMemory(memory.id) }
                .getOrDefault(emptyList())
            runCatching { memoryRepository.getByIds(listOf(memory.id)).firstOrNull() }
                .getOrNull()
                ?.let { live = it }
            sourceTitle = live.sourceConversationId?.let { raw ->
                runCatching {
                    conversationRepository.getConversationById(Uuid.parse(raw))?.title
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
            // Memory plan 1.7 - "How I know": loaded once on open and after each action.
            belief = loadBeliefDetail(memoryRepository, live)
        }
    }

    LaunchedEffect(memory.id) { reload() }

    AppBottomSheet(onDismissRequest = onDismiss) {
        // Only as tall as what it holds: a one-line memory gets a short sheet, a long trail scrolls.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.memory_detail_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // The memory itself is the hero: a quote in the serif.
            Text(
                text = stringResource(R.string.memory_detail_quote, live.content),
                style = MaterialTheme.typography.headlineSmall,
            )

            val meta = buildList {
                relativeAge(live.updatedAt ?: live.createdAt)?.let {
                    add(stringResource(R.string.memory_detail_updated_age, it))
                }
                if (live.usedCount > 0) {
                    add(stringResource(R.string.memory_used_count, live.usedCount))
                }
            }.joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // The nightly decay archives memories untouched for 90 days; the owner can bring one
            // back (it also counts as reviewed, so the next night does not archive it again).
            if (me.rerere.rikkahub.data.ai.memory.isArchivedMemory(live.tags)) {
                Text(
                    text = stringResource(R.string.memory_detail_archived),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppSecondaryButton(
                    onClick = {
                        scope.launch {
                            runCatching { memoryRepository.bringBack(live.id) }
                                .onFailure { android.util.Log.w("MemoryDetailSheet", "bring back failed", it) }
                            reload()
                        }
                    },
                ) {
                    Text(stringResource(R.string.memory_detail_bring_back))
                }
            }

            // Memory SOTA program - provenance: jump to the conversation this came from.
            sourceTitle?.let { title ->
                AppQuietButton(
                    onClick = {
                        val raw = live.sourceConversationId ?: return@AppQuietButton
                        onDismiss()
                        navController.navigate(Screen.Chat(id = raw))
                    },
                    accent = true,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Text(
                        text = stringResource(R.string.memory_detail_source, title),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Memory SOTA program - the entity/tag layer this memory participates in: people and
            // things as chips that open People, tags as quiet chips.
            val tagList = live.tags?.takeIf { it.isNotBlank() }
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (entities.isNotEmpty() || tagList.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val openPeople = stringResource(R.string.entities_title)
                    entities.forEach { entity ->
                        MemoryChip(
                            text = entity.name,
                            accent = true,
                            onClickLabel = openPeople,
                            onClick = {
                                onDismiss()
                                navController.navigate(Screen.Entities)
                            },
                        )
                    }
                    tagList.forEach { tag ->
                        MemoryChip(text = "#$tag", accent = false, onClickLabel = null, onClick = null)
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppSecondaryButton(onClick = { onEdit(live) }) {
                    Text(stringResource(R.string.memory_detail_edit))
                }
                AppSecondaryButton(onClick = { onPin(live) }) {
                    // Short labels: the settings-page pin strings carry long explanations
                    // that clipped the Forget button out of this row on narrow screens.
                    Text(
                        stringResource(
                            if (live.pinned) R.string.memory_unpin_short else R.string.memory_pin_short
                        )
                    )
                }
                // Forget deletes: it reads as dangerous.
                AppQuietButton(onClick = { onForget(live) }, contentColor = MaterialTheme.colorScheme.error) {
                    Text(stringResource(R.string.memory_recall_forget))
                }
            }

            belief?.let { detail ->
                BeliefSection(
                    detail = detail,
                    toldAt = live.createdAt,
                    onToggleQuiet = {
                        scope.launch {
                            setBeliefQuiet(memoryRepository, live.id, !detail.view.quiet)
                            reload()
                        }
                    },
                    onWrong = { onWrong(live) },
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Text(
                text = stringResource(R.string.memory_history_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 6.dp),
            )
            when {
                revisions == null -> Unit
                revisions!!.isEmpty() -> Text(
                    text = stringResource(R.string.memory_history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> {
                    // The head row is implicitly "valid to now".
                    RevisionRow(
                        label = stringResource(R.string.memory_history_current),
                        dateMs = live.updatedAt ?: live.createdAt,
                        content = live.content,
                        onRestore = null,
                    )
                    revisions!!.forEach { revision ->
                        RevisionRow(
                            label = stringResource(memoryRevisionReasonLabel(revision.reason)),
                            dateMs = revision.validTo,
                            content = revision.content,
                            // A `delete` revision is the text a deleted
                            // memory ended with. Offering Restore on it turned History into a
                            // way to write a deleted fact back into the live row (and a merged
                            // conflict could park the loser's delete row here). Show it, but do
                            // not make it a restore point.
                            onRestore = if (revision.reason == "delete") {
                                null
                            } else {
                                {
                                    scope.launch {
                                        runCatching {
                                            memoryRepository.restoreRevision(memory.id, revision.id)
                                        }
                                        reload()
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** A person, thing or tag on the memory sheet: a pill; [onClick] null shows it only. */
@Composable
private fun MemoryChip(text: String, accent: Boolean, onClickLabel: String?, onClick: (() -> Unit)?) {
    val surfaces = MaterialTheme.appSurfaces
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = if (accent) surfaces.onAccentContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (accent) surfaces.accentContainer else surfaces.raised)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** Pure mapping so the reason vocabulary stays pinned by tests. */
internal fun memoryRevisionReasonLabel(reason: String): Int = when (reason) {
    "update" -> R.string.memory_history_reason_update
    "merge" -> R.string.memory_history_reason_merge
    "conflict" -> R.string.memory_history_reason_conflict
    "delete" -> R.string.memory_history_reason_delete
    "restore" -> R.string.memory_history_reason_restore
    "review" -> R.string.memory_history_reason_review
    "insight" -> R.string.memory_history_reason_insight
    "merge+trim" -> R.string.memory_history_reason_merge_trim
    "synthesis" -> R.string.memory_history_reason_synthesis
    "forget" -> R.string.memory_history_reason_forget
    else -> R.string.memory_history_reason_edit
}

@Composable
private fun RevisionRow(
    label: String,
    dateMs: Long?,
    content: String,
    onRestore: (() -> Unit)?,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                // Small text: the accent text colour reads on the sheet where primary would not.
                color = MaterialTheme.appSurfaces.onAccentContainer,
            )
            Text(
                text = relativeAge(dateMs).orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (onRestore != null) {
                AppQuietButton(onClick = onRestore) {
                    Text(stringResource(R.string.memory_history_restore))
                }
            }
        }
        Text(
            text = content,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
