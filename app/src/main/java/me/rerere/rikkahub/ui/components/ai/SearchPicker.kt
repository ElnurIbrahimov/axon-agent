package me.rerere.rikkahub.ui.components.ai

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiSearch02
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.FileSearch
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Microscope
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.setting.SearchAbilityTagLine
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import androidx.compose.material3.Surface
import me.rerere.rikkahub.ui.theme.appSurfaces

enum class SearchMode {
    OFF,
    LOCAL,
    BUILT_IN,

    /** Research upgrade R3.1 - the next message runs deep_research (standard), then back to LOCAL. */
    RESEARCH,

    /** Research upgrade R3.1 - the next message runs deep_research (deep), then back to LOCAL. */
    DEEP,
}

/** The depth tag a message sent in [this] mode carries ("research" | "deep"), or null. */
fun SearchMode.researchDepth(): String? = when (this) {
    SearchMode.RESEARCH -> "research"
    SearchMode.DEEP -> "deep"
    else -> null
}

/** The search mode sheet: off, the app's search, the model's own, Research or Deep; and the engine. */
@Composable
fun SearchPickerSheet(
    enableSearch: Boolean,
    settings: Settings,
    researchDepth: String?,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    model: Model?,
    onDismissRequest: () -> Unit,
) {
    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ) {
        var selectingProvider by remember { mutableStateOf(false) }
        AnimatedContent(
            targetState = selectingProvider,
            transitionSpec = {
                if (targetState) {
                    slideInHorizontally { it } + fadeIn() togetherWith
                        slideOutHorizontally { -it } + fadeOut()
                } else {
                    slideInHorizontally { -it } + fadeIn() togetherWith
                        slideOutHorizontally { it } + fadeOut()
                }
            },
            label = "SearchPickerPage"
        ) { selecting ->
            if (selecting) {
                SearchProviderPicker(
                    settings = settings,
                    onUpdateSearchService = { index ->
                        onUpdateSearchService(index)
                        selectingProvider = false
                    },
                    onBack = { selectingProvider = false }
                )
            } else {
                SearchPicker(
                    enableSearch = enableSearch,
                    researchDepth = researchDepth,
                    settings = settings,
                    onUpdateSearchMode = onUpdateSearchMode,
                    model = model,
                    onSelectProvider = { selectingProvider = true },
                    onDismiss = onDismissRequest
                )
            }
        }
    }
}

@Composable
private fun SearchPicker(
    enableSearch: Boolean,
    researchDepth: String?,
    settings: Settings,
    model: Model?,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onSelectProvider: () -> Unit,
    onDismiss: () -> Unit,
) {
    val navBackStack = LocalNavController.current

    val provider = model?.findProvider(settings.providers)
    // Google 和使用 Responses API 的 OpenAI Provider 支持内置搜索
    val supportsBuiltInSearch = provider is ProviderSetting.Google ||
        provider is ProviderSetting.OpenAI && provider.useResponseApi
    // 模型是否已开启内置搜索（可能是不支持的模型残留的孤儿状态）
    val hasBuiltInSearchEnabled = model?.tools?.contains(BuiltInTools.Search) == true
    // 模型支持内置搜索，或已开启内置搜索（后者保证残留状态也能被关闭）时显示模型搜索卡片
    val showModelSearch = model != null && (supportsBuiltInSearch || hasBuiltInSearchEnabled)
    val appSearchOn = enableSearch && !hasBuiltInSearchEnabled
    val selected = when {
        hasBuiltInSearchEnabled -> SearchMode.BUILT_IN
        !enableSearch -> SearchMode.OFF
        researchDepth == "deep" -> SearchMode.DEEP
        researchDepth == "research" -> SearchMode.RESEARCH
        else -> SearchMode.LOCAL
    }

    // Research upgrade R3.1 - one depth control. Search stays on; Research and Deep apply to the
    // next message only. Tapping the selected card turns search off, as the old cards did.
    val cards = buildList {
        add(SearchModeOption(SearchMode.LOCAL, R.string.search_picker_search_title, R.string.search_picker_search_description, HugeIcons.GlobalSearch))
        add(SearchModeOption(SearchMode.RESEARCH, R.string.search_picker_research_title, R.string.search_picker_research_description, HugeIcons.FileSearch))
        add(SearchModeOption(SearchMode.DEEP, R.string.search_picker_deep_title, R.string.search_picker_deep_description, HugeIcons.Microscope))
        if (showModelSearch) {
            add(SearchModeOption(SearchMode.BUILT_IN, R.string.search_picker_model_title, R.string.search_picker_model_description, HugeIcons.AiSearch02))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.search_picker_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    onDismiss()
                    navBackStack.navigate(Screen.SettingSearch)
                }
            ) {
                Icon(HugeIcons.Settings03, contentDescription = stringResource(R.string.settings))
            }
        }

        cards.chunked(2).forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                row.forEach { card ->
                    SearchModeCard(
                        title = stringResource(card.title),
                        description = stringResource(card.description),
                        icon = card.icon,
                        selected = selected == card.mode,
                        onClick = {
                            val picked = selected != card.mode
                            onUpdateSearchMode(if (picked) card.mode else SearchMode.OFF)
                            // A one-message depth is picked right before typing: get out of the way.
                            if (picked && card.mode.researchDepth() != null) onDismiss()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
                if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }

        if (enableSearch || hasBuiltInSearchEnabled) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                if (appSearchOn) {
                    val currentService = settings.searchServices.getOrNull(settings.searchServiceSelected)
                    AppQuietButton(onClick = onSelectProvider, accent = true) {
                        Text(
                            text = buildString {
                                append(stringResource(R.string.search_picker_select_provider))
                                currentService?.let { append(" · ${it.displayName}") }
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(start = 4.dp)
                                .size(16.dp)
                        )
                    }
                }
                AppQuietButton(onClick = { onUpdateSearchMode(SearchMode.OFF) }) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(R.string.search_picker_turn_off),
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
        }
    }
}

private data class SearchModeOption(
    val mode: SearchMode,
    @StringRes val title: Int,
    @StringRes val description: Int,
    val icon: ImageVector,
)

@Composable
private fun SearchModeCard(
    title: String,
    description: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Flat tiles on the card-coloured sheet: raised, the selected mode in the soft accent.
    val containerColor by animateColorAsState(
        if (selected) {
            MaterialTheme.appSurfaces.accentContainer
        } else {
            MaterialTheme.appSurfaces.raised
        }
    )
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = if (selected) MaterialTheme.appSurfaces.onAccentContainer else MaterialTheme.colorScheme.onSurface,
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Column {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                            },
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (selected) {
                Icon(
                    imageVector = HugeIcons.CheckmarkCircle02,
                    contentDescription = null,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(20.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun SearchProviderPicker(
    settings: Settings,
    onUpdateSearchService: (Int) -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.7f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.back))
            }
            Text(
                text = stringResource(R.string.search_picker_select_provider),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }
        LazyVerticalGrid(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            columns = GridCells.Adaptive(150.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            itemsIndexed(settings.searchServices, key = { _, service -> service.id }) { index, service ->
                // Flat tiles on the card-coloured sheet: raised, the current engine in the soft accent.
                val containerColor = animateColorAsState(
                    if (settings.searchServiceSelected == index) {
                        MaterialTheme.appSurfaces.accentContainer
                    } else {
                        MaterialTheme.appSurfaces.raised
                    }
                )
                val textColor = animateColorAsState(
                    if (settings.searchServiceSelected == index) {
                        MaterialTheme.appSurfaces.onAccentContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                Surface(
                    color = containerColor.value,
                    contentColor = textColor.value,
                    onClick = {
                        onUpdateSearchService(index)
                    },
                    shape = MaterialTheme.shapes.large
                ) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AutoAIIcon(
                            name = service.displayName,
                            modifier = Modifier.size(24.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = service.displayName,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            SearchAbilityTagLine(
                                options = service,
                                modifier = Modifier
                            )
                        }
                    }
                }
            }
        }
    }
}
