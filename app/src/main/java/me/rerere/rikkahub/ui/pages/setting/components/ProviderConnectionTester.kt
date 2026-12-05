package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Connect
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.utils.UiState
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton

@Composable
fun ProviderConnectionTester(
    internalProvider: ProviderSetting,
) {
    var showTestDialog by remember { mutableStateOf(false) }
    val providerManager = koinInject<ProviderManager>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    AppQuietButton(onClick = { showTestDialog = true }) {
        Icon(HugeIcons.Connect, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.setting_provider_page_test_connection), modifier = Modifier.padding(start = 8.dp))
    }

    if (showTestDialog) {
        var model by remember(internalProvider) {
            mutableStateOf(internalProvider.models.firstOrNull { it.type == ModelType.CHAT })
        }
        var nonStreamingState: UiState<String> by remember { mutableStateOf(UiState.Idle) }
        var modelsState: UiState<String> by remember { mutableStateOf(UiState.Idle) }
        // Probes previously ran with reasoning off (AUTO) only.
        var reasoningOn by remember { mutableStateOf(false) }
        var streamingState: UiState<String> by remember { mutableStateOf(UiState.Idle) }
        var toolsState: UiState<String> by remember { mutableStateOf(UiState.Idle) }
        var streamingText by remember { mutableStateOf("") }

        fun resetStates() {
            modelsState = UiState.Idle
            nonStreamingState = UiState.Idle
            streamingState = UiState.Idle
            toolsState = UiState.Idle
            streamingText = ""
        }

        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showTestDialog = false },
            title = {
                Text(stringResource(R.string.setting_provider_page_test_connection))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ModelSelector(
                        modelId = model?.id,
                        providers = listOf(internalProvider),
                        type = ModelType.CHAT,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        model = it
                    }

                    // Reasoning toggle: surfaces providers that reject the
                    // thinking block (the F-01/F-02/F-03 class) instead of hiding them.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.setting_provider_page_reasoning))
                        Switch(checked = reasoningOn, onCheckedChange = { reasoningOn = it })
                    }

                    // Key-pool visibility: how many keys are configured and
                    // how many are currently parked by the failure registry.
                    ProviderKeyPoolStatus(internalProvider)

                    TestResultItem(
                        label = stringResource(R.string.setting_provider_page_test_non_streaming),
                        state = nonStreamingState,
                        resultText = (nonStreamingState as? UiState.Success)?.data ?: ""
                    )

                    TestResultItem(
                        label = stringResource(R.string.setting_provider_page_test_streaming),
                        state = streamingState,
                        resultText = streamingText
                    )

                    TestResultItem(
                        label = stringResource(R.string.setting_provider_page_test_tool_call),
                        state = toolsState,
                        resultText = (toolsState as? UiState.Success)?.data ?: ""
                    )

                    // A /models probe: the catalogue fetch is the surface the
                    // Add-model flow and F-13's wire-split complaints actually depend on.
                    TestResultItem(
                        label = stringResource(R.string.setting_provider_page_test_models),
                        state = modelsState,
                        resultText = (modelsState as? UiState.Success)?.data ?: ""
                    )
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showTestDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        if (model == null) return@AppPrimaryButton
                        val provider = providerManager.getProviderByType(internalProvider)
                        resetStates()
                        scope.launch {
                            launch {
                                runCatching {
                                    nonStreamingState = UiState.Loading
                                    // Probe EVERY configured key, not just the
                                    // roulette's current pick: a dead second key otherwise
                                    // only surfaces mid-conversation.
                                    val perKey = probeSettingsWithKeys(internalProvider)
                                    val lines = mutableListOf<String>()
                                    var lastText: String? = null
                                    for ((index, probe) in perKey.withIndex()) {
                                        val outcome = runCatching {
                                            val result = provider.generateText(
                                                providerSetting = probe,
                                                messages = listOf(
                                                    UIMessage.system("You are a helpful assistant"),
                                                    UIMessage.user("hello"),
                                                ),
                                                params = TextGenerationParams(
                                                    model = model!!,
                                                    customHeaders = model!!.customHeaders,
                                                    customBody = model!!.customBodies,
                                                    // The probes ran with
                                                    // reasoningLevel=AUTO only; a provider
                                                    // that 400s on the thinking block stayed
                                                    // invisible. The toggle in the dialog
                                                    // feeds MEDIUM through every probe.
                                                    reasoningLevel = if (reasoningOn) {
                                                        me.rerere.ai.core.ReasoningLevel.MEDIUM
                                                    } else {
                                                        me.rerere.ai.core.ReasoningLevel.AUTO
                                                    },
                                                )
                                            )
                                            result.message.parts
                                                .filterIsInstance<UIMessagePart.Text>()
                                                .joinToString("") { it.text }
                                        }
                                        outcome.onSuccess { text ->
                                            lastText = text
                                            if (perKey.size > 1) lines += "key #${index + 1}: ok"
                                        }.onFailure { failure ->
                                            if (perKey.size > 1) {
                                                lines += "key #${index + 1}: ${failure.message ?: failure.javaClass.simpleName}"
                                            } else {
                                                throw failure
                                            }
                                        }
                                    }
                                    if (lines.isNotEmpty()) {
                                        nonStreamingState = UiState.Success(lines.joinToString("\n"))
                                    } else {
                                        nonStreamingState = UiState.Success(lastText.orEmpty())
                                    }
                                }.onFailure { nonStreamingState = UiState.Error(it) }
                            }
                            launch {
                                runCatching {
                                    streamingState = UiState.Loading
                                    val flow = provider.streamText(
                                        providerSetting = internalProvider,
                                        messages = listOf(
                                            UIMessage.system("You are a helpful assistant"),
                                            UIMessage.user("hello"),
                                        ),
                                        params = TextGenerationParams(
                                            model = model!!,
                                            customHeaders = model!!.customHeaders,
                                            customBody = model!!.customBodies,
                                            reasoningLevel = if (reasoningOn) {
                                                me.rerere.ai.core.ReasoningLevel.MEDIUM
                                            } else {
                                                me.rerere.ai.core.ReasoningLevel.AUTO
                                            },
                                        )
                                    )
                                    flow.collect { chunk ->
                                        if (chunk is StreamChunk.TextDelta) {
                                            streamingText += chunk.text
                                        }
                                    }
                                    streamingState = UiState.Success("")
                                }.onFailure { streamingState = UiState.Error(it) }
                            }
                            launch {
                                runCatching {
                                    toolsState = UiState.Loading
                                    val testTool = Tool(
                                        name = "get_current_time",
                                        description = "Get the current date and time.",
                                        execute = { emptyList() }
                                    )
                                    val result = provider.generateText(
                                        providerSetting = internalProvider,
                                        messages = listOf(
                                            UIMessage.system("You are a helpful assistant"),
                                            UIMessage.user("Use the get_current_time tool."),
                                        ),
                                        params = TextGenerationParams(
                                            model = model!!,
                                            tools = listOf(testTool),
                                            customHeaders = model!!.customHeaders,
                                            customBody = model!!.customBodies,
                                            reasoningLevel = if (reasoningOn) {
                                                me.rerere.ai.core.ReasoningLevel.MEDIUM
                                            } else {
                                                me.rerere.ai.core.ReasoningLevel.AUTO
                                            },
                                        )
                                    )
                                    val message = result.message
                                    val toolCall = message.parts
                                        .filterIsInstance<UIMessagePart.Tool>()
                                        .firstOrNull()
                                    val resultText = if (toolCall != null) {
                                        context.getString(
                                            R.string.setting_provider_page_test_tool_called,
                                            toolCall.toolName,
                                            toolCall.input
                                        )
                                    } else {
                                        val text = message.parts
                                            .filterIsInstance<UIMessagePart.Text>()
                                            .joinToString("") { it.text }
                                        context.getString(
                                            R.string.setting_provider_page_test_tool_not_called,
                                            text
                                        )
                                    }
                                    toolsState = UiState.Success(resultText)
                                }.onFailure { toolsState = UiState.Error(it) }
                            }
                            launch {
                                runCatching {
                                    modelsState = UiState.Loading
                                    val models = provider.listModels(internalProvider)
                                    modelsState = UiState.Success(
                                        context.getString(
                                            R.string.setting_provider_page_test_models_count,
                                            models.size,
                                        ),
                                    )
                                }.onFailure { modelsState = UiState.Error(it) }
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.setting_provider_page_test))
                }
            }
        )
    }
}

@Composable
private fun TestResultItem(
    label: String,
    state: UiState<String>,
    resultText: String
) {
    var showErrorSheet by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(120.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        when (state) {
            is UiState.Idle -> Text(
                text = "—",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            is UiState.Loading -> LinearWavyProgressIndicator(modifier = Modifier.weight(1f))
            is UiState.Success -> Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "✓",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.appSurfaces.success
                )
                if (resultText.isNotBlank()) {
                    Text(
                        text = resultText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            is UiState.Error -> Text(
                text = state.error.message ?: "Error",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .clickable { showErrorSheet = true }
            )
        }
    }

    if (showErrorSheet && state is UiState.Error) {
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        val stackTrace = remember(state.error) {
            state.error.stackTraceToString()
        }
        AppBottomSheet(
            onDismissRequest = { showErrorSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.8f)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = state.error.message ?: "Error",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    text = stackTrace,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Probe every key of the apiKey-field provider types (OpenAI-compatible,
 * Claude, Google). OAuth providers keep the single probe (no key list to iterate).
 */
private fun probeSettingsWithKeys(setting: ProviderSetting): List<ProviderSetting> = when (setting) {
    is ProviderSetting.OpenAI -> {
        val keys = me.rerere.ai.util.splitApiKeys(setting.apiKey)
        if (keys.size <= 1) listOf(setting) else keys.map { setting.copy(apiKey = it) }
    }
    is ProviderSetting.Claude -> {
        val keys = me.rerere.ai.util.splitApiKeys(setting.apiKey)
        if (keys.size <= 1) listOf(setting) else keys.map { setting.copy(apiKey = it) }
    }
    is ProviderSetting.Google -> {
        val keys = me.rerere.ai.util.splitApiKeys(setting.apiKey)
        if (keys.size <= 1) listOf(setting) else keys.map { setting.copy(apiKey = it) }
    }
    else -> listOf(setting)
}

/** Key count + parked status for the connection-test dialog. */
@Composable
private fun ProviderKeyPoolStatus(provider: ProviderSetting) {
    val rawKeys = when (provider) {
        is ProviderSetting.OpenAI -> provider.apiKey
        is ProviderSetting.Claude -> provider.apiKey
        is ProviderSetting.Google -> provider.apiKey
        else -> ""
    }
    val keys = remember(rawKeys) { me.rerere.ai.util.splitApiKeys(rawKeys) }
    if (keys.size < 2) return
    val parked = remember(rawKeys) {
        me.rerere.ai.util.FailedKeyStore.parkedUntil(provider.id.toString(), keys)
            .values.count { it > 0L }
    }
    val fmt = remember { java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()) }
    val nextRecovery = remember(rawKeys) {
        me.rerere.ai.util.FailedKeyStore.parkedUntil(provider.id.toString(), keys)
            .values.filter { it > 0L }.maxOrNull()?.let { fmt.format(java.util.Date(it)) }
    }
    Text(
        text = if (parked > 0) {
            stringResource(R.string.setting_provider_page_key_pool_parked, keys.size, parked, nextRecovery.orEmpty())
        } else {
            stringResource(R.string.setting_provider_page_key_pool, keys.size)
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
