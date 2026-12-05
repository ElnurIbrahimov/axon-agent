package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.AppSegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ai.ModelListSheet
import me.rerere.rikkahub.ui.components.ai.ReasoningButton
import me.rerere.rikkahub.ui.components.ai.rememberModelListState
import me.rerere.rikkahub.data.ai.metadata.ModelMetadataStore
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTabs
import me.rerere.rikkahub.utils.only
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
fun SettingModelPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState { 2 }
    val scope = rememberCoroutineScope()

    AppPage(
        title = stringResource(R.string.setting_model_page_title),
    ) { contentPadding ->
        // The kit's segmented tabs under the title, as Library does; a stock bottom navigation
        // bar read as app-level navigation, not two halves of one page.
        Column(modifier = Modifier.fillMaxSize().padding(contentPadding.only(top = true))) {
            AppTabs(
                tabs = listOf(
                    stringResource(R.string.setting_model_page_tab_model),
                    stringResource(R.string.setting_model_page_tab_prompt),
                ),
                selectedIndex = pagerState.currentPage,
                onSelect = { scope.launch { pagerState.animateScrollToPage(it) } },
                modifier = Modifier
                    .padding(contentPadding.only(start = true, end = true))
                    .padding(bottom = 8.dp),
            )
            val body = contentPadding.only(start = true, end = true, bottom = true)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) { page ->
                when (page) {
                    0 -> ModelSettingsPage(settings = settings, vm = vm, contentPadding = body)
                    1 -> PromptSettingsPage(settings = settings, vm = vm, contentPadding = body)
                }
            }
        }
    }
}

@Composable
private fun ModelSettingsPage(settings: Settings, vm: SettingVM, contentPadding: PaddingValues) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_chat_model),
                description = stringResource(R.string.setting_model_page_chat_model_desc),
                modelId = settings.chatModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(chatModelId = it.id) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_fast_model),
                description = stringResource(R.string.setting_model_page_fast_model_desc),
                modelId = settings.fastModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(fastModelId = it.id) } },
                reasoningLevel = settings.fastModelReasoningLevel,
                onUpdateReasoningLevel = {
                    vm.updateSettings { latest -> latest.copy(fastModelReasoningLevel = it) }
                },
            )
        }
        item {
            PlanningPassSettingItem(settings = settings, vm = vm)

            SmartRoutingSettingItem(settings = settings, vm = vm)
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_translate_model),
                description = stringResource(R.string.setting_model_page_translate_model_desc),
                modelId = settings.translateModeId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(translateModeId = it.id) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_ocr_model),
                description = stringResource(R.string.setting_model_page_ocr_model_desc),
                modelId = settings.ocrModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(ocrModelId = it.id) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_compress_model),
                description = stringResource(R.string.setting_model_page_compress_model_desc),
                modelId = settings.compressModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(compressModelId = it.id) } },
            )
        }
        item {
            AutoCompactionSettingItem(settings = settings, vm = vm)
        }
        item {
            ResponseStreamRetrySettingItem(settings = settings, vm = vm)
        }
        item {
            ModelMetadataSettingItem(settings = settings, vm = vm)
        }
    }
}

@Composable
private fun ResponseStreamRetrySettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    var maxRetries by remember(settings.responseStreamMaxRetries) {
        mutableStateOf(settings.responseStreamMaxRetries.toString())
    }

    AppCardGroup {
        item(
            headlineContent = {
                Text(stringResource(R.string.setting_model_page_response_stream_retries))
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.setting_model_page_response_stream_retries_desc))
                    AppTextField(
                        value = maxRetries,
                        onValueChange = { value ->
                            maxRetries = value.filter(Char::isDigit).take(2)
                            maxRetries.toIntOrNull()?.let { parsed ->
                                val normalized = parsed.coerceIn(0, 10)
                                if (normalized != settings.responseStreamMaxRetries) {
                                    vm.updateSettings { current ->
                                        current.copy(responseStreamMaxRetries = normalized)
                                    }
                                }
                            }
                        },
                        singleLine = true,
                        labelText = stringResource(R.string.setting_model_page_response_stream_retries_input),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focusState ->
                                if (!focusState.isFocused) {
                                    val normalized = maxRetries.toIntOrNull()
                                        ?.coerceIn(0, 10)
                                        ?: settings.responseStreamMaxRetries
                                    maxRetries = normalized.toString()
                                    vm.updateSettings { current ->
                                        if (current.responseStreamMaxRetries == normalized) {
                                            current
                                        } else {
                                            current.copy(responseStreamMaxRetries = normalized)
                                        }
                                    }
                                }
                            },
                    )
                }
            },
        )
    }
}

@Composable
private fun AutoCompactionSettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    var threshold by remember(settings.autoCompactionThresholdPercent) {
        mutableFloatStateOf(settings.autoCompactionThresholdPercent.toFloat())
    }
    var tokenThreshold by remember(settings.autoCompactionThresholdTokensK) {
        mutableStateOf(settings.autoCompactionThresholdTokensK.toString())
    }
    var compactionTargetTokensK by remember(settings.contextCompactionTargetTokensK) {
        mutableStateOf(settings.contextCompactionTargetTokensK?.toString().orEmpty())
    }
    var keepRecentToolCalls by remember(settings.autoCompactionKeepRecentToolCalls) {
        mutableStateOf(settings.autoCompactionKeepRecentToolCalls.toString())
    }

    AppCardGroup {
        row(
            title = R.string.setting_model_page_enable_auto_compaction,
            subtitle = R.string.setting_model_page_enable_auto_compaction_desc,
            checked = settings.enableAutoCompaction,
            onCheckedChange = {
                vm.updateSettings { current -> current.copy(enableAutoCompaction = it) }
            },
        )
        if (settings.enableAutoCompaction) {
            item(
                headlineContent = {
                    Text(stringResource(R.string.setting_model_page_auto_compaction_threshold))
                },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.setting_model_page_auto_compaction_threshold_desc))
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            val modes = listOf(
                                AutoCompactionThresholdMode.PERCENT to
                                    stringResource(R.string.setting_model_page_auto_compaction_mode_percent),
                                AutoCompactionThresholdMode.TOKENS to
                                    stringResource(R.string.setting_model_page_auto_compaction_mode_tokens),
                            )
                            modes.forEachIndexed { index, (mode, label) ->
                                AppSegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                                    selected = settings.autoCompactionThresholdMode == mode,
                                    onClick = {
                                        if (settings.autoCompactionThresholdMode != mode) {
                                            vm.updateSettings { current ->
                                                current.copy(autoCompactionThresholdMode = mode)
                                            }
                                        }
                                    },
                                ) {
                                    Text(label)
                                }
                            }
                        }
                        if (settings.autoCompactionThresholdMode == AutoCompactionThresholdMode.PERCENT) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Slider(
                                    value = threshold,
                                    onValueChange = { value ->
                                        threshold = (value / 5f).toInt().times(5).toFloat()
                                    },
                                    onValueChangeFinished = {
                                        vm.updateSettings { current ->
                                            current.copy(
                                                autoCompactionThresholdPercent = threshold.toInt()
                                            )
                                        }
                                    },
                                    valueRange = 5f..95f,
                                    steps = 17,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("${threshold.toInt()}%")
                            }
                        } else {
                            AppTextField(
                                value = tokenThreshold,
                                onValueChange = { value ->
                                    tokenThreshold = value.filter(Char::isDigit).take(7)
                                    tokenThreshold.toIntOrNull()?.let { parsed ->
                                        val normalized = parsed.coerceIn(1, Int.MAX_VALUE / 1_000)
                                        if (normalized != settings.autoCompactionThresholdTokensK) {
                                            vm.updateSettings { current ->
                                                current.copy(autoCompactionThresholdTokensK = normalized)
                                            }
                                        }
                                    }
                                },
                                singleLine = true,
                                suffix = { Text("k") },
                                labelText = stringResource(R.string.setting_model_page_auto_compaction_tokens),
                                supportingText = {
                                    Text(stringResource(R.string.setting_model_page_auto_compaction_tokens_desc))
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { focusState ->
                                        if (!focusState.isFocused) {
                                            val parsed = tokenThreshold.toIntOrNull()
                                            if (parsed == null) {
                                                tokenThreshold = settings.autoCompactionThresholdTokensK.toString()
                                            } else {
                                                val normalized = parsed.coerceIn(1, Int.MAX_VALUE / 1_000)
                                                tokenThreshold = normalized.toString()
                                                if (normalized != settings.autoCompactionThresholdTokensK) {
                                                    vm.updateSettings { current ->
                                                        current.copy(autoCompactionThresholdTokensK = normalized)
                                                    }
                                                }
                                            }
                                        }
                                    },
                            )
                        }
                    }
                },
            )
            item(
                headlineContent = {
                    Text(stringResource(R.string.setting_model_page_auto_compaction_keep_tool_calls))
                },
                supportingContent = {
                    AppTextField(
                        value = keepRecentToolCalls,
                        onValueChange = { value ->
                            keepRecentToolCalls = value.filter(Char::isDigit).take(4)
                            keepRecentToolCalls.toIntOrNull()?.let { parsed ->
                                val normalized = parsed.coerceIn(0, 1_000)
                                if (normalized != settings.autoCompactionKeepRecentToolCalls) {
                                    vm.updateSettings { current ->
                                        current.copy(autoCompactionKeepRecentToolCalls = normalized)
                                    }
                                }
                            }
                        },
                        singleLine = true,
                        supportingText = {
                            Text(
                                stringResource(
                                    R.string.setting_model_page_auto_compaction_keep_tool_calls_desc
                                )
                            )
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { focusState ->
                                if (!focusState.isFocused) {
                                    val normalized = keepRecentToolCalls.toIntOrNull()
                                        ?.coerceIn(0, 1_000)
                                        ?: settings.autoCompactionKeepRecentToolCalls
                                    keepRecentToolCalls = normalized.toString()
                                    if (normalized != settings.autoCompactionKeepRecentToolCalls) {
                                        vm.updateSettings { current ->
                                            current.copy(autoCompactionKeepRecentToolCalls = normalized)
                                        }
                                    }
                                }
                            },
                    )
                },
            )
        }
        item(
            headlineContent = {
                Text(stringResource(R.string.setting_model_page_context_compaction_target))
            },
            supportingContent = {
                AppTextField(
                    value = compactionTargetTokensK,
                    onValueChange = { value ->
                        compactionTargetTokensK = value.filter(Char::isDigit).take(7)
                        val normalized = compactionTargetTokensK.toIntOrNull()
                            ?.coerceIn(1, Int.MAX_VALUE / 1_000)
                        if (normalized != settings.contextCompactionTargetTokensK) {
                            vm.updateSettings { current ->
                                current.copy(contextCompactionTargetTokensK = normalized)
                            }
                        }
                    },
                    singleLine = true,
                    suffix = { Text("k") },
                    supportingText = {
                        Text(stringResource(R.string.setting_model_page_context_compaction_target_desc))
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focusState ->
                            if (!focusState.isFocused) {
                                val normalized = compactionTargetTokensK.toIntOrNull()
                                    ?.coerceIn(1, Int.MAX_VALUE / 1_000)
                                val normalizedValue = normalized?.toString().orEmpty()
                                compactionTargetTokensK = normalizedValue
                                if (normalized != settings.contextCompactionTargetTokensK) {
                                    vm.updateSettings { current ->
                                        current.copy(contextCompactionTargetTokensK = normalized)
                                    }
                                }
                            }
                        },
                )
            },
        )
    }
}

@Composable
private fun SmartRoutingSettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    AppCardGroup {
        row(
            title = R.string.setting_model_page_smart_routing,
            subtitle = R.string.setting_model_page_smart_routing_desc,
            checked = settings.smartRoutingEnabled,
            onCheckedChange = {
                vm.updateSettings { current -> current.copy(smartRoutingEnabled = it) }
            },
        )
        row(
            title = R.string.setting_step_effort_title,
            subtitle = R.string.setting_step_effort_desc,
            checked = settings.stepEffortRouting,
            onCheckedChange = {
                vm.updateSettings { current -> current.copy(stepEffortRouting = it) }
            },
        )
    }
}

@Composable
private fun PlanningPassSettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    AppCardGroup {
        row(
            title = R.string.setting_model_page_enable_planning,
            subtitle = R.string.setting_model_page_enable_planning_desc,
            checked = settings.enablePlanningPass,
            onCheckedChange = {
                vm.updateSettings { current -> current.copy(enablePlanningPass = it) }
            },
        )
        row(
            title = R.string.setting_model_page_enable_reflection,
            subtitle = R.string.setting_model_page_enable_reflection_desc,
            checked = settings.enableReflectionRetry,
            onCheckedChange = {
                vm.updateSettings { current -> current.copy(enableReflectionRetry = it) }
            },
        )
    }
}

@Composable
private fun ModelSettingItem(
    title: String,
    description: String,
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    onSelect: (Model) -> Unit,
    reasoningLevel: ReasoningLevel? = null,
    onUpdateReasoningLevel: ((ReasoningLevel) -> Unit)? = null,
) {
    val state = rememberModelListState(
        modelId = modelId,
        providers = providers,
        type = ModelType.CHAT,
    )

    Column {
        AppCardGroup(title = title) {
            item(
                onClick = { state.open() },
                headlineContent = { Text(title) },
                trailingContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = state.currentModel?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) }
                                ?: stringResource(R.string.model_list_select_model),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            HugeIcons.ArrowRight01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                },
            )
            if (reasoningLevel != null && onUpdateReasoningLevel != null) {
                item(
                    headlineContent = { Text(stringResource(R.string.assistant_page_thinking_budget)) },
                    trailingContent = {
                        ReasoningButton(
                            reasoningLevel = reasoningLevel,
                            onUpdateReasoningLevel = onUpdateReasoningLevel,
                        )
                    },
                )
            }
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
    }

    ModelListSheet(state = state, onSelect = onSelect)
}


@Composable
private fun ModelMetadataSettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    val store = koinInject<ModelMetadataStore>()
    val cache by store.cache.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var lastError by remember { mutableStateOf<String?>(null) }

    AppCardGroup(title = stringResource(R.string.setting_model_metadata_title)) {
        item(
            headlineContent = { Text(stringResource(R.string.setting_model_metadata_refresh)) },
            supportingContent = {
                val status = when {
                    refreshing -> stringResource(R.string.setting_model_metadata_refreshing)
                    lastError != null -> stringResource(
                        R.string.setting_model_metadata_failed,
                        lastError.orEmpty().take(160),
                    )
                    cache.entries.isEmpty() -> stringResource(R.string.setting_model_metadata_empty)
                    else -> stringResource(
                        R.string.setting_model_metadata_status,
                        cache.entries.size,
                        fmtMetadataTs(cache.fetchedAt),
                    )
                }
                Text(status)
            },
            trailingContent = {
                AppQuietButton(
                    enabled = !refreshing,
                    accent = true,
                    onClick = {
                        scope.launch {
                            refreshing = true
                            lastError = null
                            lastError = store.refresh(settings.providers.map { it.name })
                                .exceptionOrNull()?.message
                            refreshing = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.setting_model_metadata_refresh_now))
                }
            },
        )
        row(
            title = R.string.setting_model_metadata_auto,
            subtitle = R.string.setting_model_metadata_auto_desc,
            checked = settings.modelMetadataAutoRefresh,
            onCheckedChange = { enabled ->
                vm.updateSettings { current -> current.copy(modelMetadataAutoRefresh = enabled) }
            },
        )
    }
}

private val METADATA_TS_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun fmtMetadataTs(ts: Long): String =
    if (ts <= 0L) "-" else Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(METADATA_TS_FORMAT)
