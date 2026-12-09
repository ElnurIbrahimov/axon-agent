package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.hugeicons.stroke.ArrowExpand01
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelAbility
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.FileSearch
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Microscope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.room.RoomModels
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.ui.theme.appSurfaces

/** The composer's pickers, which open from the "+" sheet, the state chips and the chat header. */
enum class ComposerPicker { Model, Search, Reasoning }

/** Which composer picker is open. Hoisted so the page (header, "+" sheet) can open one too. */
@Stable
class ComposerPickerState {
    var current by mutableStateOf<ComposerPicker?>(null)
        private set

    fun show(picker: ComposerPicker) {
        current = picker
    }

    fun dismiss() {
        current = null
    }
}

@Composable
fun rememberComposerPickerState(): ComposerPickerState = remember { ComposerPickerState() }

/**
 * What the composer is set to: search mode, thinking, and whether the model can think at all.
 * [thinkingOn] means an explicit level was picked; Auto (the assistant default) shows no chip.
 */
internal data class ComposerModes(
    val searchOn: Boolean,
    val researchDepth: String?,
    val builtInSearch: Boolean,
    val canReason: Boolean,
    val thinkingOn: Boolean,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
)

internal fun composerModes(settings: Settings, enableSearch: Boolean, researchDepth: String?): ComposerModes {
    val model = settings.getCurrentChatModel()
    val builtInSearch = model?.tools?.contains(BuiltInTools.Search) == true
    val canReason = model?.abilities?.contains(ModelAbility.REASONING) == true
    return ComposerModes(
        searchOn = enableSearch || builtInSearch || researchDepth != null,
        researchDepth = researchDepth,
        builtInSearch = builtInSearch,
        canReason = canReason,
        thinkingOn = canReason && settings.getCurrentAssistant().reasoningLevel.let { it != ReasoningLevel.OFF && it != ReasoningLevel.AUTO },
        reasoningLevel = shownReasoningLevel(
            settings.getCurrentAssistant().reasoningLevel,
            onDevice = model?.isOnDevice(settings) == true,
        ),
    )
}

@Composable
private fun ComposerModes.searchLabel(): String = when {
    researchDepth == "deep" -> stringResource(R.string.search_picker_deep_title)
    researchDepth == "research" -> stringResource(R.string.search_picker_research_title)
    else -> stringResource(R.string.search_picker_search_title)
}

private fun ComposerModes.searchIcon(): ImageVector = when (researchDepth) {
    "deep" -> HugeIcons.Microscope
    "research" -> HugeIcons.FileSearch
    else -> HugeIcons.GlobalSearch
}

/**
 * The "+" sheet's composer rows: the model, web search and thinking. Each opens the picker it
 * names. The header and the composer chip open the same pickers. In a room ([room]) the model
 * and thinking apply to everyone, and the rows show the room's picks.
 */
@Composable
fun ComposerOptions(
    settings: Settings,
    enableSearch: Boolean,
    researchDepth: String?,
    onOpen: (ComposerPicker) -> Unit,
    room: RoomModels.Summary? = null,
) {
    val modes = composerModes(settings, enableSearch, researchDepth)
    Column(modifier = Modifier.fillMaxWidth()) {
        val model = if (room != null) (room.model as? RoomModels.Pick.One)?.model else settings.getCurrentChatModel()
        ComposerOptionRow(
            icon = HugeIcons.AiBrain01,
            title = stringResource(R.string.composer_model),
            value = when {
                model != null -> prettyModelName(model.displayName, model.modelId)
                room?.model == RoomModels.Pick.Mixed -> stringResource(R.string.composer_room_models_mixed)
                else -> stringResource(R.string.composer_model_none)
            },
            onClick = { onOpen(ComposerPicker.Model) },
        )
        ComposerOptionRow(
            icon = modes.searchIcon(),
            title = stringResource(R.string.use_web_search),
            value = when {
                modes.researchDepth != null -> modes.searchLabel()
                modes.builtInSearch -> stringResource(R.string.search_picker_model_title)
                enableSearch -> stringResource(R.string.search_picker_search_title)
                else -> stringResource(R.string.reasoning_off)
            },
            onClick = { onOpen(ComposerPicker.Search) },
        )
        if (room?.canReason ?: modes.canReason) {
            ComposerOptionRow(
                icon = HugeIcons.Idea01,
                title = stringResource(R.string.composer_thinking),
                value = when {
                    room == null -> modes.reasoningLevel.label()
                    room.reasoning != null -> room.reasoning.label()
                    else -> stringResource(R.string.composer_room_thinking_own)
                },
                onClick = { onOpen(ComposerPicker.Reasoning) },
            )
        }
    }
}

@Composable
private fun ComposerOptionRow(icon: ImageVector, title: String, value: String, onClick: () -> Unit) {
    ListItem(
        leadingContent = { PlusSheetIcon(icon) },
        headlineContent = { Text(title) },
        supportingContent = { PlusSheetValue(value) },
        trailingContent = { PlusSheetChevron() },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick),
    )
}

/** A "+" sheet row's icon, on a round badge. */
@Composable
internal fun PlusSheetIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSurface) {
    androidx.compose.material3.Surface(
        shape = androidx.compose.foundation.shape.CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = tint,
        modifier = Modifier.size(40.dp),
    ) {
        androidx.compose.foundation.layout.Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

/** A "+" sheet row's current value, under its title. */
@Composable
internal fun PlusSheetValue(value: String) {
    Text(
        text = value,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Marks a "+" sheet row that opens a picker or a dialog. */
@Composable
internal fun PlusSheetChevron() {
    Icon(
        imageVector = HugeIcons.ArrowRight01,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(18.dp),
    )
}
