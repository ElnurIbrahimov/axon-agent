package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantRequestPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()

    AppPage(title = stringResource(R.string.assistant_page_tab_request)) { padding ->
        AssistantRequestContent(
            innerPadding = padding,
            assistant = assistant,
            providers = settings.providers,
            onUpdate = { vm.update(it) }
        )
    }
}

@Composable
internal fun AssistantRequestContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    providers: List<ProviderSetting>,
    onUpdate: (Assistant) -> Unit
) {
    // The padding sits inside the scroll, so the content scrolls under the bars.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(innerPadding)
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CustomHeaders(
            headers = assistant.customHeaders,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customHeaders = it
                    )
                )
            }
        )

        HorizontalDivider()

        CustomBodies(
            customBodies = assistant.customBodies,
            onUpdate = {
                onUpdate(
                    assistant.copy(
                        customBodies = it
                    )
                )
            }
        )

        HorizontalDivider()

        TokenBudgetSection(
            assistant = assistant,
            onUpdate = onUpdate,
        )

        HorizontalDivider()

        FallbackModelsSection(
            fallbackModelIds = assistant.fallbackModelIds,
            providers = providers,
            onUpdate = { onUpdate(assistant.copy(fallbackModelIds = it)) },
        )
    }
}

/**
 * Wire-up round - ordered fallback models for cross-provider failover: add via the model
 * picker, reorder with the arrow buttons (retry order = top to bottom), remove with the
 * trash button. Runtime skips entries whose provider got disabled or removed.
 */
@Composable
private fun FallbackModelsSection(
    fallbackModelIds: List<Uuid>,
    providers: List<ProviderSetting>,
    onUpdate: (List<Uuid>) -> Unit,
) {
    AppCardGroup(title = stringResource(R.string.assistant_request_fallback_models)) {
        item(
            headlineContent = {},
            supportingContent = {
                Text(
                    text = stringResource(R.string.assistant_request_fallback_models_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
        )
        fallbackModelIds.forEachIndexed { index, modelId ->
            item(
                headlineContent = {
                    val model = providers.findModelById(modelId)
                    Text(
                        text = model?.displayName?.ifBlank { null }
                            ?: model?.modelId
                            ?: modelId.toString(),
                    )
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (index > 0) {
                            IconButton(onClick = {
                                val updated = fallbackModelIds.toMutableList()
                                updated.add(index - 1, updated.removeAt(index))
                                onUpdate(updated)
                            }) {
                                Icon(
                                    HugeIcons.ArrowUp01,
                                    contentDescription = stringResource(R.string.assistant_request_fallback_move_up),
                                )
                            }
                        }
                        if (index < fallbackModelIds.lastIndex) {
                            IconButton(onClick = {
                                val updated = fallbackModelIds.toMutableList()
                                updated.add(index + 1, updated.removeAt(index))
                                onUpdate(updated)
                            }) {
                                Icon(
                                    HugeIcons.ArrowDown01,
                                    contentDescription = stringResource(R.string.assistant_request_fallback_move_down),
                                )
                            }
                        }
                        IconButton(onClick = {
                            val updated = fallbackModelIds.toMutableList()
                            updated.removeAt(index)
                            onUpdate(updated)
                        }) {
                            Icon(
                                HugeIcons.Delete01,
                                contentDescription = stringResource(R.string.assistant_request_fallback_remove),
                            )
                        }
                    }
                },
            )
        }
        // MAX_FAILOVER_CHAIN includes the primary; allowing 4 fallbacks
        // let the 4th sit in the UI but never be tried.
        if (fallbackModelIds.size < me.rerere.rikkahub.service.MAX_FAILOVER_CHAIN - 1) {
            item(
                headlineContent = {},
                trailingContent = {
                    ModelSelector(
                        modelId = null,
                        providers = providers,
                        type = ModelType.CHAT,
                    ) { model ->
                        if (model.id !in fallbackModelIds) {
                            onUpdate(fallbackModelIds + model.id)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun TokenBudgetSection(
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
) {
    var softText by remember(assistant.tokenBudgetSoftCap) {
        mutableStateOf(assistant.tokenBudgetSoftCap?.toString().orEmpty())
    }
    var hardText by remember(assistant.tokenBudgetHardCap) {
        mutableStateOf(assistant.tokenBudgetHardCap?.toString().orEmpty())
    }
    var softFocused by remember { mutableStateOf(false) }
    var hardFocused by remember { mutableStateOf(false) }

    AppCardGroup(title = stringResource(R.string.assistant_request_token_budget)) {
        item(
            headlineContent = { Text(stringResource(R.string.assistant_request_soft_cap)) },
            supportingContent = {
                AppTextField(
                    value = softText,
                    onValueChange = { softText = it.filter(Char::isDigit).take(9) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            if (softFocused && !state.isFocused) {
                                val value = softText.toIntOrNull()
                                if (value != assistant.tokenBudgetSoftCap) {
                                    onUpdate(assistant.copy(tokenBudgetSoftCap = value))
                                }
                            }
                            softFocused = state.isFocused
                        },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.assistant_request_hard_cap)) },
            supportingContent = {
                AppTextField(
                    value = hardText,
                    onValueChange = { hardText = it.filter(Char::isDigit).take(9) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            if (hardFocused && !state.isFocused) {
                                val value = hardText.toIntOrNull()
                                if (value != assistant.tokenBudgetHardCap) {
                                    onUpdate(assistant.copy(tokenBudgetHardCap = value))
                                }
                            }
                            hardFocused = state.isFocused
                        },
                )
            },
        )
        row(
            title = R.string.assistant_request_budget_alerts,
            subtitle = R.string.assistant_request_budget_alerts_desc,
            checked = assistant.tokenBudgetAlertsEnabled,
            onCheckedChange = { onUpdate(assistant.copy(tokenBudgetAlertsEnabled = it)) },
        )
    }
}
