package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.Image03
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Text
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.metadata.withMetadataFor
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.components.ui.icons.HeartIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.toDp
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.appSurfaces

// The image-generation picker should surface any model that can OUTPUT images, not only ones
// explicitly typed IMAGE: a model added before its type was known, or one the user tagged with an
// image output modality by hand, still belongs there. Chat/embedding pickers stay an exact match.
internal fun Model.matchesPickerType(pickerType: ModelType): Boolean =
    type == pickerType ||
        (pickerType == ModelType.IMAGE && Modality.IMAGE in outputModalities)

class ModelListState internal constructor(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
) {
    var modelId by mutableStateOf(modelId)
        private set

    var providers by mutableStateOf(providers)
        private set

    var type by mutableStateOf(type)
        private set

    var visible by mutableStateOf(false)
        private set

    val currentModel: Model?
        get() = modelId?.let { providers.findModelById(it) }

    val filteredProviders: List<ProviderSetting>
        get() = providers.fastFilter { provider ->
            provider.enabled && provider.models.fastAny { model -> model.matchesPickerType(type) }
        }

    fun open() {
        visible = true
    }

    fun close() {
        visible = false
    }

    internal fun update(
        modelId: Uuid?,
        providers: List<ProviderSetting>,
        type: ModelType,
    ) {
        this.modelId = modelId
        this.providers = providers
        this.type = type
    }
}

@Composable
fun rememberModelListState(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
): ModelListState {
    return remember {
        ModelListState(
            modelId = modelId,
            providers = providers,
            type = type,
        )
    }.also {
        it.update(
            modelId = modelId,
            providers = providers,
            type = type,
        )
    }
}

@Composable
fun ModelSelector(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    allowClear: Boolean = false,
    onSelect: (Model) -> Unit
) {
    val state = rememberModelListState(
        modelId = modelId,
        providers = providers,
        type = type,
    )

    ModelSelectorButton(
        state = state,
        modifier = modifier,
        onlyIcon = onlyIcon,
        allowClear = allowClear,
        onClear = { onSelect(Model()) },
    )

    ModelListSheet(
        state = state,
        onSelect = onSelect,
    )
}

@Composable
internal fun ModelSelectorButton(
    state: ModelListState,
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    asTextPill: Boolean = false,
    allowClear: Boolean = false,
    onClear: () -> Unit = {},
) {
    val model = state.currentModel

    if (!onlyIcon) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppQuietButton(
                onClick = {
                    state.open()
                },
                modifier = modifier,
                accent = true,
            ) {
                model?.modelId?.let {
                    AutoAIIcon(
                        it, Modifier
                            .padding(end = 4.dp)
                            .size(36.dp),
                        color = Color.Transparent
                    )
                }
                Text(
                    text = model?.let { prettyModelName(it.displayName, it.modelId) }
                        ?: stringResource(R.string.model_list_select_model),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (allowClear && model != null) {
                IconButton(
                    onClick = onClear,
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.accessibility_clear_model_selection)
                    )
                }
            }
        }
    } else if (asTextPill) {
        // Icon-only rendering squashed wordmark logos into illegible
        // micro-text (the Xiaomi MiMo asset is a stacked wordmark) and mixed brand-mark
        // weights with the toggle buttons beside it. The composer shows the model NAME as
        // a compact readable pill instead; full logos stay in the picker sheet.
        Surface(
            onClick = { state.open() },
            modifier = modifier.minimumInteractiveComponentSize(),
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 9.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = model?.let { prettyModelName(it.displayName, it.modelId) }
                        ?: stringResource(R.string.model_list_select_model),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    // Shrinks (and ellipsizes) when the composer row is tight; the row gives
                    // the pill only the room its fixed-size neighbours leave.
                    modifier = Modifier
                        .widthIn(max = 200.dp)
                        .weight(1f, fill = false),
                )
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    } else {
        IconButton(
            onClick = {
                state.open()
            },
        ) {
            if (model != null) {
                AutoAIIcon(
                    modifier = Modifier.size(36.dp),
                    name = model.modelId,
                    color = Color.Transparent
                )
            } else {
                Icon(
                    imageVector = HugeIcons.AiMagic,
                    contentDescription = stringResource(R.string.setting_model_page_chat_model),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
fun ModelListSheet(
    state: ModelListState,
    onSelect: (Model) -> Unit,
) {
    if (!state.visible) return

    val coroutineScope = rememberCoroutineScope()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )

    fun dismiss() {
        coroutineScope.launch {
            sheetState.hide()
            state.close()
        }
    }

    AppBottomSheet(
        onDismissRequest = {
            state.close()
        },
        sheetState = sheetState,
    ) {
        val maxSheetHeight = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height * 0.8f).toDp() }
        Column(
            modifier = Modifier
                .padding(8.dp)
                .heightIn(max = maxSheetHeight)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val pickHaptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
            var recentIds by rememberSharedPreferenceString(RECENT_MODELS_KEY)
            ModelList(
                currentModel = state.modelId,
                providers = state.filteredProviders,
                modelType = state.type,
                recentIds = parseRecentModelIds(recentIds),
                onSelect = {
                    // A light confirm, as the other choices in the app give.
                    pickHaptics.confirm()
                    recentIds = pushRecentModelId(parseRecentModelIds(recentIds), it.id.toString())
                    onSelect(it)
                    dismiss()
                },
                onDismiss = {
                    dismiss()
                }
            )
        }
    }
}

/**
 * The provider pill for the list's first visible row: the last provider whose header is above it,
 * by its index in [providerIds]; null at the top of the list or above every provider.
 */
internal fun pillIndexFor(firstVisible: Int, positions: Map<Uuid, Int>, providerIds: List<Uuid>): Int? {
    if (firstVisible <= 0) return null
    val current = positions.entries.findLast { firstVisible > it.value } ?: return null
    return providerIds.indexOf(current.key).takeIf { it >= 0 }
}

@Composable
private fun ColumnScope.ModelList(
    currentModel: Uuid? = null,
    providers: List<ProviderSetting>,
    modelType: ModelType,
    recentIds: List<String> = emptyList(),
    onSelect: (Model) -> Unit,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val settingsStore = koinInject<SettingsStore>()
    val settings = settingsStore.settingsFlow
        .collectAsStateWithLifecycle()

    val favoriteModels = settings.value.favoriteModels.mapNotNull { modelId ->
        val model = settings.value.providers.findModelById(modelId) ?: return@mapNotNull null
        if (!model.matchesPickerType(modelType)) return@mapNotNull null
        val provider = model.findProvider(providers = settings.value.providers, checkOverwrite = false) ?: return@mapNotNull null
        model to provider
    }

    var searchKeywords by remember { mutableStateOf("") }
    val searchKeyboard = LocalSoftwareKeyboardController.current

    val typeFilteredModelsByProvider = remember(providers, modelType) {
        providers.associate { provider ->
            provider.id to provider.models.fastFilter { it.matchesPickerType(modelType) }
        }
    }

    val searchFilteredModelsByProvider = remember(providers, modelType, searchKeywords) {
        providers.associate { provider ->
            provider.id to provider.models.fastFilter {
                it.matchesPickerType(modelType) &&
                    matchesModelSearch(searchableModelName(it), it.modelId, provider.name, searchKeywords)
            }
        }
    }
    // Favourites follow the search too; they used to stay listed whatever was typed.
    val shownFavoriteModels = remember(favoriteModels, searchKeywords) {
        favoriteModels.filter { (model, provider) ->
            matchesModelSearch(searchableModelName(model), model.modelId, provider.name, searchKeywords)
        }
    }
    val nothingMatches = searchKeywords.isNotBlank() && shownFavoriteModels.isEmpty() &&
        searchFilteredModelsByProvider.values.all { it.isEmpty() }

    // A favourite is listed once, under Favourites (all matches show while searching).
    val favoriteIds = remember(favoriteModels) { favoriteModels.map { it.first.id }.toSet() }
    val shownModelsByProvider = remember(searchFilteredModelsByProvider, favoriteIds, searchKeywords) {
        if (searchKeywords.isNotBlank()) {
            searchFilteredModelsByProvider
        } else {
            searchFilteredModelsByProvider.mapValues { (_, models) -> models.filterNot { it.id in favoriteIds } }
        }
    }
    // The last few models picked that are not favourites, newest first.
    val recentModels = remember(recentIds, favoriteIds, providers, modelType, searchKeywords) {
        if (searchKeywords.isNotBlank()) {
            emptyList()
        } else {
            recentIds.mapNotNull { id ->
                providers.firstNotNullOfOrNull { provider ->
                    provider.models.firstOrNull { it.id.toString() == id }?.let { it to provider }
                }
            }.filter { (model, _) -> model.id !in favoriteIds && model.matchesPickerType(modelType) }.take(3)
        }
    }
    val recentBlock = if (recentModels.isEmpty()) 0 else 1 + recentModels.size

    // 计算当前选中模型的位置
    val selectedModelPosition = remember(currentModel, favoriteModels, providers, shownModelsByProvider, recentModels) {
        if (currentModel == null) return@remember 0

        var position = 0

        // 跳过无providers提示
        if (providers.isEmpty()) {
            position += 1
        }

        // 检查是否在收藏列表中
        val favoriteIndex = favoriteModels.indexOfFirst { it.first.id == currentModel }
        if (favoriteIndex >= 0) {
            if (favoriteModels.isNotEmpty()) {
                position += 1 // favorite header
            }
            position += favoriteIndex
            return@remember position
        }

        // 跳过收藏列表
        if (favoriteModels.isNotEmpty()) {
            position += 1 // favorite header
            position += favoriteModels.size
        }

        val recentIndex = recentModels.indexOfFirst { it.first.id == currentModel }
        if (recentIndex >= 0) return@remember position + 1 + recentIndex
        position += recentBlock

        // 在providers中查找
        for (provider in providers) {
            position += 1 // provider header
            val models = shownModelsByProvider[provider.id].orEmpty()
            val modelIndex = models.indexOfFirst { it.id == currentModel }
            if (modelIndex >= 0) {
                position += modelIndex
                return@remember position
            }
            position += models.size
        }

        0
    }

    // Open one item above the selected model: the sticky provider header pins over the top
    // item, so starting on the model itself hid its first line under the header.
    val lazyListState = rememberLazyListState(
        initialFirstVisibleItemIndex = (selectedModelPosition - 1).coerceAtLeast(0)
    )
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // 计算favorite models在列表中的位置偏移
        var favoriteStartIndex = 0
        if (providers.isEmpty()) {
            favoriteStartIndex = 1 // no providers item
        }
        if (favoriteModels.isNotEmpty()) {
            favoriteStartIndex += 1 // favorite header
        }

        val fromIndex = from.index - favoriteStartIndex
        val toIndex = to.index - favoriteStartIndex

        // 只处理favorite models范围内的拖拽 (and not while a search filters the favourites)
        if (searchKeywords.isBlank() && fromIndex >= 0 && toIndex >= 0 &&
            fromIndex < favoriteModels.size && toIndex < favoriteModels.size
        ) {
            val newFavoriteModels = settings.value.favoriteModels.toMutableList().apply {
                add(toIndex, removeAt(fromIndex))
            }
            coroutineScope.launch {
                settingsStore.update { oldSettings ->
                    oldSettings.copy(favoriteModels = newFavoriteModels)
                }
            }
        }
    }
    val haptic = LocalHapticFeedback.current

    val providerPositions = remember(providers, shownFavoriteModels, shownModelsByProvider, recentBlock, nothingMatches) {
        var currentIndex = 0
        if (providers.isEmpty()) {
            currentIndex = 1 // no providers item
        }
        if (nothingMatches) currentIndex += 1
        if (shownFavoriteModels.isNotEmpty()) {
            currentIndex += 1 // favorite header
            currentIndex += shownFavoriteModels.size // favorite models
        }
        currentIndex += recentBlock

        providers.map { provider ->
            val position = currentIndex
            currentIndex += 1 // provider header
            currentIndex += shownModelsByProvider[provider.id].orEmpty().size
            provider.id to position
        }.toMap()
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        AppTextField(
            value = searchKeywords,
            onValueChange = { searchKeywords = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    text = stringResource(R.string.model_list_search_placeholder),
                )
            },
            shape = RoundedCornerShape(50),
            colors = TextFieldDefaults.colors(
                unfocusedIndicatorColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
            ),
            leadingIcon = {
                Icon(HugeIcons.Search01, null)
            },
            trailingIcon = if (searchKeywords.isNotEmpty()) {
                {
                    IconButton(onClick = { searchKeywords = "" }) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.model_list_search_clear))
                    }
                }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { searchKeyboard?.hide() }),
            maxLines = 1,
        )
    }

    // The providers as small pills under the search: a tap jumps to that provider's models.
    val providerBadgeListState = rememberLazyListState()
    // Read through these: the effect below lives as long as the list, while a search changes
    // both (it used to read the first composition's, so the pill followed the wrong provider).
    val latestPositions by rememberUpdatedState(providerPositions)
    val latestProviders by rememberUpdatedState(providers)
    LaunchedEffect(lazyListState) {
        // The pills follow the list as it scrolls.
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        snapshotFlow { lazyListState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .debounce(100)
            .collect { index ->
                val pill = pillIndexFor(index, latestPositions, latestProviders.map { it.id })
                if (pill != null) {
                    providerBadgeListState.animateScrollToItem(pill)
                } else {
                    providerBadgeListState.requestScrollToItem(0)
                }
            }
    }
    if (providers.size > 1) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp),
            state = providerBadgeListState
        ) {
            items(providers, key = { it.id }) { provider ->
                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.appSurfaces.raised)
                        .clickable {
                            val position = providerPositions[provider.id] ?: 0
                            coroutineScope.launch {
                                lazyListState.animateScrollToItem(position)
                            }
                        }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AutoAIIcon(name = provider.name, modifier = Modifier.size(14.dp))
                    Text(
                        provider.name,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    LazyColumn(
        state = lazyListState,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(8.dp),
        modifier = Modifier
            .weight(1f, fill = false)
            .fillMaxWidth(),
    ) {
        if (providers.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.model_list_no_providers),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.extendColors.gray6,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }

        if (nothingMatches) {
            item {
                Text(
                    text = stringResource(R.string.model_list_no_match),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        if (shownFavoriteModels.isNotEmpty()) {
            stickyHeader {
                Text(
                    text = stringResource(R.string.model_list_favorite),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.appSurfaces.card)
                        .padding(horizontal = 8.dp)
                        .padding(bottom = 4.dp, top = 8.dp)
                )
            }

            items(
                items = shownFavoriteModels,
                key = { "favorite:" + it.first.id.toString() }
            ) { (model, provider) ->
                ReorderableItem(
                    state = reorderableState,
                    key = "favorite:" + model.id.toString()
                ) { isDragging ->
                    ModelItem(
                        model = model,
                        onSelect = onSelect,
                        modifier = Modifier
                            .scale(if (isDragging) 0.95f else 1f)
                            .animateItem(),
                        providerSetting = provider,
                        select = model.id == currentModel,
                        onDismiss = {
                            onDismiss()
                        },
                        tail = {
                            IconButton(
                                onClick = {
                                    coroutineScope.launch {
                                        settingsStore.update { settings ->
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels.filter { it != model.id }
                                            )
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    HeartIcon,
                                    contentDescription = stringResource(R.string.chat_message_remove_favorite),
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                        dragHandle = {
                            Icon(
                                imageVector = HugeIcons.DragDropHorizontal,
                                contentDescription = null,
                                modifier = Modifier.longPressDraggableHandle(
                                    onDragStarted = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    }
                                )
                            )
                        }
                    )
                }
            }
        }

        if (recentModels.isNotEmpty()) {
            stickyHeader(key = "header:recent") {
                Text(
                    text = stringResource(R.string.model_list_recent),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.appSurfaces.card)
                        .padding(horizontal = 8.dp)
                        .padding(bottom = 4.dp, top = 8.dp)
                )
            }
            items(items = recentModels, key = { "recent:" + it.first.id.toString() }) { (model, provider) ->
                ModelItem(
                    model = model,
                    onSelect = onSelect,
                    modifier = Modifier.animateItem(),
                    providerSetting = provider,
                    select = model.id == currentModel,
                    onDismiss = { onDismiss() },
                )
            }
        }

        providers.fastForEach { providerSetting ->
            stickyHeader(key = "header:${providerSetting.id}") {
                // Sticky headers draw over the rows scrolling beneath them: without a
                // background the provider name was painted across the model row under it.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.appSurfaces.card)
                        .padding(horizontal = 8.dp)
                        .padding(bottom = 4.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The name takes the line and the balance sits at its right end (a fill=false
                    // name and a weighted spacer split the free space and left it mid-header).
                    Text(
                        text = providerSetting.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )

                    ProviderBalanceText(
                        providerSetting = providerSetting,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            items(
                items = shownModelsByProvider[providerSetting.id].orEmpty(),
                key = { it.id }
            ) { model ->
                val favorite = settings.value.favoriteModels.contains(model.id)
                ModelItem(
                    model = model,
                    onSelect = onSelect,
                    modifier = Modifier.animateItem(),
                    providerSetting = providerSetting,
                    select = currentModel == model.id,
                    onDismiss = {
                        onDismiss()
                    },
                    tail = {
                        IconButton(
                            onClick = {
                                coroutineScope.launch {
                                    settingsStore.update { settings ->
                                        if (favorite) {
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels.filter { it != model.id }
                                            )

                                        } else {
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels + model.id
                                            )
                                        }
                                    }
                                }
                            }
                        ) {
                            if (favorite) {
                                Icon(
                                    HeartIcon,
                                    contentDescription = stringResource(R.string.chat_message_remove_favorite),
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                Icon(
                                    imageVector = HugeIcons.Favourite,
                                    contentDescription = stringResource(R.string.chat_message_add_favorite),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                )
            }
        }
    }

}

@Composable
private fun ModelItem(
    model: Model,
    providerSetting: ProviderSetting,
    select: Boolean,
    onSelect: (Model) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    tail: @Composable RowScope.() -> Unit = {},
    dragHandle: @Composable (RowScope.() -> Unit)? = null
) {
    val navController = LocalNavController.current
    val interactionSource = remember { MutableInteractionSource() }
    // A flat tile on the card-coloured picker sheet; the current model carries a tick (a whole
    // tile in the accent colour was loud). TalkBack hears which model is the current one.
    Surface(
        modifier = modifier.semantics { selected = select },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 16.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .combinedClickable(
                        enabled = true,
                        onLongClick = {
                            onDismiss()
                            navController.navigate(
                                Screen.SettingProviderDetail(
                                    providerSetting.id.toString()
                                )
                            )
                        },
                        onClick = { onSelect(model) },
                        interactionSource = interactionSource,
                        indication = LocalIndication.current
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // The current model is ticked on its icon, so the tick sits in one column in every
                // list (Recent has no heart; drawn before the heart it moved about).
                Box {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        AutoAIIcon(
                            name = model.modelId,
                            modifier = Modifier
                                .padding(4.dp)
                                .size(32.dp)
                        )
                    }
                    if (select) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = 4.dp, y = 4.dp)
                                .size(18.dp)
                                .border(2.dp, MaterialTheme.appSurfaces.raised, CircleShape)
                                .padding(2.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = HugeIcons.Tick01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(10.dp),
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = prettyModelName(model.displayName, model.modelId),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    // What models.dev knows fills the gaps: the window and the price per million.
                    val priced = remember(model, providerSetting.name) { model.withMetadataFor(providerSetting) }
                    val contextText = priced.contextLength?.takeIf { it > 0 }?.let {
                        stringResource(R.string.model_list_context, compactContext(it))
                    }
                    val inPrice = priced.pricePromptPerToken?.let { formatPerMillion(it * 1_000_000) }
                    val outPrice = priced.priceCompletionPerToken?.let { formatPerMillion(it * 1_000_000) }
                    val priceText = when {
                        inPrice != null && outPrice != null -> stringResource(R.string.model_list_price, inPrice, outPrice)
                        inPrice != null -> stringResource(R.string.model_list_price_in, inPrice)
                        else -> null
                    }
                    val capabilities = listOfNotNull(providerSetting.name.takeIf { it.isNotBlank() }, contextText, priceText) +
                        modelCapabilityLabels(priced)
                    if (capabilities.isNotEmpty()) {
                        Text(
                            text = capabilities.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalContentColor.current.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                tail()
            }
            dragHandle?.let { it() }
        }
    }
}

/**
 * What the picker says about a model, in words. A chat model that reads and writes text is
 * the default and gets no label; only what sets a model apart is listed.
 */
@Composable
private fun modelCapabilityLabels(model: Model): List<String> = buildList {
    when (model.type) {
        ModelType.CHAT -> Unit
        ModelType.EMBEDDING -> add(stringResource(R.string.setting_provider_page_embedding_model))
        ModelType.IMAGE -> add(stringResource(R.string.setting_provider_page_image_model))
    }
    if (Modality.IMAGE in model.inputModalities) add(stringResource(R.string.model_tag_vision))
    if (Modality.IMAGE in model.outputModalities) add(stringResource(R.string.model_tag_image_output))
    if (ModelAbility.TOOL in model.abilities) add(stringResource(R.string.model_tag_tools))
    if (ModelAbility.REASONING in model.abilities) add(stringResource(R.string.model_tag_reasoning))
}

@Composable
fun ModelTypeTag(model: Model) {
    Tag(
        type = TagType.INFO
    ) {
        Text(
            text = stringResource(
                when (model.type) {
                    ModelType.CHAT -> R.string.setting_provider_page_chat_model
                    ModelType.EMBEDDING -> R.string.setting_provider_page_embedding_model
                    ModelType.IMAGE -> R.string.setting_provider_page_image_model
                }
            )
        )
    }
}

@Composable
fun ModelModalityTag(model: Model) {
    Tag(
        type = TagType.SUCCESS
    ) {
        model.inputModalities.fastForEach { modality ->
            Icon(
                imageVector = when (modality) {
                    Modality.TEXT -> HugeIcons.Text
                    Modality.IMAGE -> HugeIcons.Image03
                },
                contentDescription = null,
                modifier = Modifier
                    .size(LocalTextStyle.current.lineHeight.toDp())
                    .padding(1.dp)
            )
        }
        Icon(
            imageVector = HugeIcons.ArrowRight01,
            contentDescription = null,
            modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp())
        )
        model.outputModalities.fastForEach { modality ->
            Icon(
                imageVector = when (modality) {
                    Modality.TEXT -> HugeIcons.Text
                    Modality.IMAGE -> HugeIcons.Image03
                },
                contentDescription = null,
                modifier = Modifier
                    .size(LocalTextStyle.current.lineHeight.toDp())
                    .padding(1.dp)
            )
        }
    }
}

@Composable
fun ModelAbilityTag(model: Model) {
    model.abilities.fastForEach { ability ->
        when (ability) {
            ModelAbility.TOOL -> {
                Tag(
                    type = TagType.WARNING
                ) {
                    Icon(
                        imageVector = HugeIcons.Tools,
                        contentDescription = null,
                        modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp())
                    )
                }
            }

            ModelAbility.REASONING -> {
                Tag(
                    type = TagType.INFO
                ) {
                    Icon(
                        painter = painterResource(R.drawable.deepthink),
                        contentDescription = null,
                        modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp()),
                    )
                }
            }
        }
    }
}

/** The name as stored and as shown ("claude-opus-4-5" also finds "Opus 4.5"). */
private fun searchableModelName(model: Model): String =
    model.displayName + " " + prettyModelName(model.displayName, model.modelId)

/** A model matches the search when every typed word is in its name, its id or its provider's name. */
internal fun matchesModelSearch(displayName: String, modelId: String, providerName: String, query: String): Boolean {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return true
    val haystack = "$displayName $modelId $providerName"
    return words.all { haystack.contains(it, ignoreCase = true) }
}

/** "128K", "1M", "32K": a context window in short form (binary sizes read as their round names). */
internal fun compactContext(tokens: Int): String {
    // 128,000 is a round thousand that happens to divide by 1024; only true binary sizes read as binary.
    val binary = tokens % 1024 == 0 && tokens % 1000 != 0
    val thousands = if (binary) tokens / 1024.0 else tokens / 1000.0
    return if (thousands >= 1000) {
        val millions = if (binary) tokens / (1024.0 * 1024.0) else tokens / 1_000_000.0
        trimDecimal(millions) + "M"
    } else {
        trimDecimal(thousands) + "K"
    }
}

/** A price per million tokens, short: "$0.27", "$1.10", "$15", "$0.075" (two figures below ten cents). */
internal fun formatPerMillion(usd: Double): String {
    val amount = when {
        usd <= 0.0 -> "0"
        usd < 0.1 -> java.math.BigDecimal.valueOf(usd)
            .round(java.math.MathContext(2))
            .stripTrailingZeros()
            .toPlainString()
        else -> String.format(java.util.Locale.ROOT, "%.2f", usd).removeSuffix(".00")
    }
    return "\$" + amount
}

private fun trimDecimal(value: Double): String =
    if (value % 1.0 == 0.0) value.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", value)

private const val RECENT_MODELS_KEY = "model_picker_recent"

internal fun parseRecentModelIds(stored: String?): List<String> =
    stored?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

/** The picked id goes first; the list keeps five, without repeats. */
internal fun pushRecentModelId(current: List<String>, id: String): String =
    (listOf(id) + current.filter { it != id }).take(5).joinToString(",")
