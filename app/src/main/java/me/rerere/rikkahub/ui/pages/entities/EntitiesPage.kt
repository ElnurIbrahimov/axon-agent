package me.rerere.rikkahub.ui.pages.entities

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.Monogram
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.SourceSerifText
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalString
import org.koin.androidx.compose.koinViewModel

/**
 * Backlog - People & things: read-only browser over the entities (people, places,
 * projects) extracted from memories. Each row is a face: the name's monogram, how many memories
 * name it and when it last came up. Tap an entity to see every linked memory.
 */
@Composable
fun EntitiesPage(vm: EntitiesVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()

    AppPage(title = stringResource(R.string.entities_title)) { innerPadding ->
        when {
            state.loading -> {
                SkeletonList(modifier = Modifier.padding(innerPadding))
            }

            state.entities.isEmpty() -> {
                EmptyState(
                    icon = HugeIcons.UserGroup,
                    text = stringResource(R.string.entities_empty),
                    modifier = Modifier.padding(innerPadding),
                )
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = innerPadding + PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.entities, key = { it.id }) { entity ->
                        EntityRow(
                            entity = entity,
                            stats = state.stats[entity.id],
                            maybeTwo = entity.id in state.ambiguous,
                            onClick = { vm.select(entity) },
                            modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }

    state.selected?.let { entity ->
        PersonSheet(
            entity = entity,
            state = state,
            onDismiss = { vm.select(null) },
            onConfirmSame = vm::confirmSame,
            onStartSplit = vm::startSplit,
            onTogglePick = vm::togglePick,
            onSplit = vm::split,
            onMerge = vm::merge,
        )
    }
}

@Composable
private fun EntityRow(
    entity: MemoryEntityRow,
    stats: EntityStats?,
    maybeTwo: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Monogram(name = entity.name)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entity.name,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                stats?.let {
                    Text(
                        text = entityMeta(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // M4 - the internal type ("no_insight", "one_person") is not shown; a name that may be two people is.
            if (maybeTwo) {
                Tag(type = TagType.WARNING) { Text(stringResource(R.string.entities_maybe_two)) }
            }
        }
    }
}

/** "4 memories · mentioned today". */
@Composable
private fun entityMeta(stats: EntityStats): String {
    val count = pluralStringResource(R.plurals.entities_memory_count, stats.count, stats.count)
    val last = stats.lastMentionedAt?.let { mentionedLabel(it) }
    return listOfNotNull(count, last).joinToString(" · ")
}

/** When a person last came up, as he would say it: today, yesterday, or "last mentioned 3 Mar". */
@Composable
private fun mentionedLabel(ms: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    return when (day) {
        today -> stringResource(R.string.entities_mentioned_today)
        today.minusDays(1) -> stringResource(R.string.entities_mentioned_yesterday)
        else -> stringResource(R.string.entities_mentioned_on, personDay(day, today))
    }
}

/** "3 Mar" this year, "3 Mar 2025" before, in the phone's order of day and month (never ISO). */
internal fun personDay(day: LocalDate, today: LocalDate): String = day.toLocalString(includeYear = day.year != today.year)

/** A memory's day as a "3 Mar" label. */
private fun memoryDay(ms: Long, today: LocalDate): String =
    personDay(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate(), today)

/**
 * M7f - one person's page: the nightly summary, upcoming dates, what is known (with its date and an
 * "may be outdated" mark) and the chat each memory came from. M4 - a name that may be two people
 * can be confirmed as one, split (pick the memories that belong to the other), or merged with
 * another entry of the same name.
 */
@Composable
private fun PersonSheet(
    entity: MemoryEntityRow,
    state: EntitiesVM.UiState,
    onDismiss: () -> Unit,
    onConfirmSame: () -> Unit,
    onStartSplit: (Boolean) -> Unit,
    onTogglePick: (Int) -> Unit,
    onSplit: () -> Unit,
    onMerge: (MemoryEntityRow) -> Unit,
) {
    val nav = me.rerere.rikkahub.ui.context.LocalNavController.current
    val today = remember { LocalDate.now() }
    val memories = state.memories
    val summary = memories.firstOrNull { me.rerere.rikkahub.data.ai.memory.INSIGHT_TAG in me.rerere.rikkahub.data.ai.memory.tagList(it.tags) }
    val upcoming = memories.mapNotNull { m -> me.rerere.rikkahub.data.ai.memory.memoryEventDate(m.tags)?.takeIf { !it.isBefore(today) }?.let { m to it } }
        .sortedBy { it.second }
    val upcomingIds = upcoming.mapTo(HashSet()) { it.first.id }
    val facts = memories.filter { it.id != summary?.id && it.id !in upcomingIds }
    val maybeTwo = entity.id in state.ambiguous
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                // The last memory card scrolled under the 3-button nav bar.
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PersonHeader(name = entity.name, stats = state.stats[entity.id])
            if (maybeTwo) {
                TwoPeopleNotice(
                    roles = state.roles,
                    splitting = state.splitting,
                    onConfirmSame = onConfirmSame,
                    onStartSplit = onStartSplit,
                )
            }
            state.sameName.forEach { other ->
                AppQuietButton(onClick = { onMerge(other) }) { Text(stringResource(R.string.entities_merge_with, other.name)) }
            }
            if (state.splitting) {
                Text(
                    text = stringResource(R.string.entities_split_hint, entity.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppPrimaryButton(
                    onClick = onSplit,
                    enabled = state.picked.isNotEmpty() && state.picked.size < memories.size,
                ) { Text(stringResource(R.string.entities_split_move, state.picked.size)) }
            }
            when {
                state.memoriesLoading -> SkeletonList(rows = 3)
                memories.isEmpty() -> Text(
                    stringResource(R.string.entities_no_memories),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    summary?.takeIf { !state.splitting }?.let { row ->
                        item(key = "summary") {
                            // The nightly summary reads like a note about them, in the reading serif.
                            Text(
                                text = row.content,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontFamily = SourceSerifText,
                                    fontSize = 17.sp,
                                    lineHeight = 25.sp,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                    if (upcoming.isNotEmpty()) {
                        item(key = "h-upcoming") { AppSectionHeader(stringResource(R.string.entities_upcoming)) }
                        items(upcoming, key = { "u" + it.first.id }) { (memory, day) ->
                            PersonFact(memory, label = personDay(day, today), state, onTogglePick, onOpenChat = { openChat(nav, it) })
                        }
                    }
                    if (facts.isNotEmpty()) {
                        item(key = "h-known") { AppSectionHeader(stringResource(R.string.entities_known)) }
                        items(facts, key = { "f" + it.id }) { memory ->
                            PersonFact(memory, label = factLabel(memory, today), state, onTogglePick, onOpenChat = { openChat(nav, it) })
                        }
                    }
                }
            }
            Spacer(Modifier.size(12.dp))
        }
    }
}

/** The sheet's head: a big monogram, the name in the serif and how often they come up. */
@Composable
private fun PersonHeader(name: String, stats: EntityStats?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Monogram(name = name, size = 72.dp)
        Text(
            text = name,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        stats?.let {
            Text(
                text = entityMeta(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** M4 - "may be two people" as a soft warning panel with its two answers, not red body text. */
@Composable
private fun TwoPeopleNotice(
    roles: Set<String>,
    splitting: Boolean,
    onConfirmSame: () -> Unit,
    onStartSplit: (Boolean) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 4.dp)) {
            Text(
                text = stringResource(R.string.entities_two_people, roles.joinToString(" · ")),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            ) {
                AppQuietButton(onClick = onConfirmSame, contentColor = MaterialTheme.colorScheme.onTertiaryContainer) {
                    Text(stringResource(R.string.entities_same_person))
                }
                AppQuietButton(onClick = { onStartSplit(!splitting) }, accent = true) {
                    Text(stringResource(if (splitting) R.string.cancel else R.string.entities_split))
                }
            }
        }
    }
}

private fun openChat(nav: me.rerere.rikkahub.ui.context.Navigator, conversationId: String) {
    runCatching { kotlin.uuid.Uuid.parse(conversationId) }
        .onFailure { android.util.Log.w("EntitiesPage", "bad chat id $conversationId", it) }
        .getOrNull()
        ?.let { me.rerere.rikkahub.utils.navigateToChatPage(nav, it) }
}

/** The date a fact carries: its event day, or the day it was last written, as "3 Mar". */
private fun factLabel(memory: AssistantMemory, today: LocalDate): String? =
    me.rerere.rikkahub.data.ai.memory.memoryEventDate(memory.tags)?.let { personDay(it, today) }
        ?: (memory.updatedAt ?: memory.createdAt)?.let { memoryDay(it, today) }

@Composable
private fun PersonFact(
    memory: AssistantMemory,
    label: String?,
    state: EntitiesVM.UiState,
    onTogglePick: (Int) -> Unit,
    onOpenChat: (String) -> Unit,
) {
    // Raised tiles: the sheet is card-coloured, so a card tile would vanish.
    Surface(
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.splitting) {
                AppCheck(checked = memory.id in state.picked, onCheckedChange = { onTogglePick(memory.id) })
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = memory.content, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                val stale = me.rerere.rikkahub.data.ai.memory.isSuspectStale(memory.tags)
                val meta = listOfNotNull(label, if (stale) stringResource(R.string.memory_review_reason_outdated) else null)
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (stale) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            memory.sourceConversationId?.takeIf { !state.splitting }?.let { chat ->
                AppQuietButton(onClick = { onOpenChat(chat) }) { Text(stringResource(R.string.entities_open_chat)) }
            }
        }
    }
}
