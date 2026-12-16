package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.data.datastore.findModelById
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.draw.clip
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.pickableAssistants
import me.rerere.rikkahub.data.model.pickableTags
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberAssistantState
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import androidx.compose.material3.Surface
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The assistant switcher sheet without a trigger of its own: the sidebar's serif assistant
 * name opens it. Picking an assistant goes through the same state as before.
 */
@Composable
fun AssistantPickerHost(
    settings: Settings,
    onUpdateSettings: (Settings) -> Unit,
    show: Boolean,
    onDismiss: () -> Unit,
) {
    val state = rememberAssistantState(settings, onUpdateSettings)
    if (show) {
        AssistantPickerSheet(
            settings = settings,
            currentAssistant = state.currentAssistant,
            onAssistantSelected = { assistant ->
                onDismiss()
                state.setSelectAssistant(assistant)
            },
            onDismiss = onDismiss,
        )
    }
}

@Composable
private fun AssistantPickerSheet(
    settings: Settings,
    currentAssistant: Assistant,
    onAssistantSelected: (Assistant) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()
    val defaultAssistantName = stringResource(R.string.assistant_page_default_assistant)

    // 标签过滤状态
    var selectedTagIds by remember { mutableStateOf(emptySet<Uuid>()) }

    var query by remember { mutableStateOf("") }

    // 根据选中的标签过滤助手
    val filteredAssistants = remember(settings.assistants, selectedTagIds, query) {
        // Crew members are not picked to chat with: they work for their lead.
        val pickable = settings.pickableAssistants()
        val byTag = if (selectedTagIds.isEmpty()) {
            pickable
        } else {
            pickable.filter { assistant ->
                assistant.tags.any { tagId -> tagId in selectedTagIds }
            }
        }
        if (query.isBlank()) byTag else byTag.filter { it.name.contains(query.trim(), ignoreCase = true) }
    }

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.8f)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.assistant_page_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            // A search field once the list is long.
            if (settings.assistants.size > 8) {
                AppTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.assistant_picker_search)) },
                    singleLine = true,
                    shape = RoundedCornerShape(50),
                )
            }

            // 标签过滤器
            if (settings.pickableTags().isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 8.dp)
                ) {
                    items(settings.pickableTags(), key = { tag -> tag.id }) { tag ->
                        AppFilterChip(
                            onClick = {
                                selectedTagIds = if (tag.id in selectedTagIds) {
                                    selectedTagIds - tag.id
                                } else {
                                    selectedTagIds + tag.id
                                }
                            },
                            label = { Text(tag.name) },
                            selected = tag.id in selectedTagIds,
                            shape = RoundedCornerShape(50),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            // 助手列表
            val navController = LocalNavController.current
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filteredAssistants, key = { it.id }) { assistant ->
                    val checked = assistant.id == currentAssistant.id
                    val onEdit: () -> Unit = {
                        scope.launch {
                            sheetState.hide()
                            onDismiss()
                            navController.navigate(Screen.AssistantDetail(assistant.id.toString()))
                        }
                    }
                    // Flat tiles on the card-coloured sheet: raised, the current one in the soft
                    // accent with a tick. A tap picks; a hold opens the assistant's settings.
                    Surface(
                        modifier = Modifier
                            .animateItem()
                            .clip(MaterialTheme.shapes.large)
                            .combinedClickable(
                                onClick = { onAssistantSelected(assistant) },
                                onLongClick = onEdit,
                                onLongClickLabel = stringResource(R.string.accessibility_edit_assistant),
                            )
                            .semantics { selected = checked },
                        shape = MaterialTheme.shapes.large,
                        color = if (checked) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.raised,
                        contentColor = if (checked) MaterialTheme.appSurfaces.onAccentContainer else MaterialTheme.colorScheme.onSurface,
                    ) {
                        AssistantItem(
                            assistant = assistant,
                            defaultAssistantName = defaultAssistantName,
                            modelName = (assistant.chatModelId ?: settings.chatModelId)
                                ?.let { settings.providers.findModelById(it) }?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) },
                            checked = checked,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantItem(
    assistant: Assistant,
    defaultAssistantName: String,
    modelName: String?,
    checked: Boolean,
) {
    ListItem(
        headlineContent = {
            Text(
                text = assistant.name.ifEmpty { defaultAssistantName },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        leadingContent = {
            UIAvatar(
                name = assistant.name.ifEmpty { defaultAssistantName },
                value = assistant.avatar,
                modifier = Modifier.size(32.dp)
            )
        },
        supportingContent = modelName?.let {
            {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = if (checked) {
            { Icon(imageVector = HugeIcons.Tick02, contentDescription = null, modifier = Modifier.size(20.dp)) }
        } else null,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
