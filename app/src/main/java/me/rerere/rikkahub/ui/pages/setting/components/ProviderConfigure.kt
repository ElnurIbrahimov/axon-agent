package me.rerere.rikkahub.ui.pages.setting.components

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.AppSegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.HorizontalDivider
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenRouterRouting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.llamacpp.LlamaCppCatalog
import me.rerere.llamacpp.LlamaCppCatalogEntry
import me.rerere.locallm.AcceleratorStatus
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.litert.LiteRtCatalog
import me.rerere.locallm.litert.LiteRtCatalogEntry
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.api.HuggingFaceModelSearch
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.locallm.SettingLocalLlmViewModel
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.launch
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.MemoryGuard
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.reflect.KClass
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppTabs
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.theme.appSurfaces

@Composable
fun ProviderConfigure(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    onEdit: (provider: ProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
    ) {
        // Which API a provider added by hand speaks. Only the three wire formats: Codex, Grok
        // and Gemini OAuth are sign-in subscriptions, not formats, and six squeezed buttons
        // wrapped mid-word on a phone.
        val formats = listOf(ProviderSetting.OpenAI::class, ProviderSetting.Claude::class, ProviderSetting.Google::class)
        if (!provider.builtIn && provider::class in formats) {
            AppTabs(
                tabs = listOf(
                    stringResource(R.string.setting_provider_format_openai),
                    stringResource(R.string.setting_provider_format_anthropic),
                    stringResource(R.string.setting_provider_format_gemini),
                ),
                selectedIndex = formats.indexOf(provider::class),
                onSelect = { onEdit(provider.convertTo(formats[it])) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        when (provider) {
            is ProviderSetting.OpenAI -> {
                ProviderConfigureOpenAI(provider, onEdit)
            }

            is ProviderSetting.Google -> {
                ProviderConfigureGoogle(provider, onEdit)
            }

            is ProviderSetting.Claude -> {
                ProviderConfigureClaude(provider, onEdit)
            }

            is ProviderSetting.AICore -> {
                ProviderConfigureAICore(provider, onEdit)
            }

            is ProviderSetting.LiteRtLocal -> {
                ProviderConfigureLiteRT(provider, onEdit)
            }

            is ProviderSetting.LlamaCppLocal -> {
                ProviderConfigureLlamaCpp(provider, onEdit)
            }

            is ProviderSetting.Codex -> Unit
            is ProviderSetting.Grok -> Unit
            is ProviderSetting.GeminiOAuth -> Unit
        }
    }
}

fun ProviderSetting.convertTo(type: KClass<out ProviderSetting>): ProviderSetting {
    if (this::class == type) return this

    val apiKey = when (this) {
        is ProviderSetting.OpenAI -> this.apiKey
        is ProviderSetting.Google -> this.apiKey
        is ProviderSetting.Claude -> this.apiKey
        is ProviderSetting.AICore -> "" // on-device, no API key
        is ProviderSetting.LiteRtLocal -> "" // on-device, no API key
        is ProviderSetting.LlamaCppLocal -> "" // on-device, no API key
        is ProviderSetting.Codex -> "" // OAuth, no API key
        is ProviderSetting.Grok -> "" // OAuth, no API key
        is ProviderSetting.GeminiOAuth -> "" // OAuth, no API key
    }
    val sourceBaseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
        is ProviderSetting.AICore -> "" // on-device, no base URL
        is ProviderSetting.LiteRtLocal -> "" // on-device, no base URL
        is ProviderSetting.LlamaCppLocal -> "" // on-device, no base URL
        is ProviderSetting.Codex -> "" // OAuth, no base URL
        is ProviderSetting.Grok -> "" // OAuth, no base URL
        is ProviderSetting.GeminiOAuth -> "" // OAuth, no base URL
    }
    val targetDefaultBaseUrl = when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI().baseUrl
        ProviderSetting.Google::class -> ProviderSetting.Google().baseUrl
        ProviderSetting.Claude::class -> ProviderSetting.Claude().baseUrl
        ProviderSetting.AICore::class -> ""
        // OAuth shapes carry no base URL.
        ProviderSetting.Codex::class -> ""
        ProviderSetting.Grok::class -> ""
        ProviderSetting.GeminiOAuth::class -> ""
        else -> error("Unsupported provider type: $type")
    }
    val convertedBaseUrl = sourceBaseUrl.convertToTargetBaseUrl(targetDefaultBaseUrl)

    return when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl
        )
        ProviderSetting.Google::class -> ProviderSetting.Google(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl
        )
        ProviderSetting.Claude::class -> ProviderSetting.Claude(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl
        )

        ProviderSetting.AICore::class -> ProviderSetting.AICore(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
        )

        // Convert INTO the OAuth shapes (the Add flow's type selector).
        ProviderSetting.Codex::class -> ProviderSetting.Codex(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
        )

        ProviderSetting.Grok::class -> ProviderSetting.Grok(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
        )

        ProviderSetting.GeminiOAuth::class -> ProviderSetting.GeminiOAuth(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
        )

        else -> error("Unsupported provider type: $type")
    }
}

internal fun ProviderSetting.defaultBaseUrlForReset(): String {
    val defaultProvider = DEFAULT_PROVIDERS.find { it.id == id }
    if (defaultProvider != null) {
        when (this) {
            is ProviderSetting.OpenAI -> if (defaultProvider is ProviderSetting.OpenAI) return defaultProvider.baseUrl
            is ProviderSetting.Google -> if (defaultProvider is ProviderSetting.Google) return defaultProvider.baseUrl
            is ProviderSetting.Claude -> if (defaultProvider is ProviderSetting.Claude) return defaultProvider.baseUrl
            is ProviderSetting.AICore -> return "" // on-device, no base URL
            is ProviderSetting.LiteRtLocal -> return "" // on-device, no base URL
            is ProviderSetting.LlamaCppLocal -> return "" // on-device, no base URL
            is ProviderSetting.Codex -> return "" // OAuth, no base URL
            is ProviderSetting.Grok -> return "" // OAuth, no base URL
            is ProviderSetting.GeminiOAuth -> return "" // OAuth, no base URL
        }
    }
    return when (this) {
        is ProviderSetting.OpenAI -> ProviderSetting.OpenAI().baseUrl
        is ProviderSetting.Google -> ProviderSetting.Google().baseUrl
        is ProviderSetting.Claude -> ProviderSetting.Claude().baseUrl
        is ProviderSetting.AICore -> ""
        is ProviderSetting.LiteRtLocal -> ""
        is ProviderSetting.LlamaCppLocal -> ""
        is ProviderSetting.Codex -> ""
        is ProviderSetting.Grok -> ""
        is ProviderSetting.GeminiOAuth -> ""
    }
}

internal fun ProviderSetting.resetBaseUrlToDefault(): ProviderSetting {
    val defaultBaseUrl = defaultBaseUrlForReset()
    return when (this) {
        is ProviderSetting.OpenAI -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Google -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Claude -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.AICore -> this // no base URL to reset
        is ProviderSetting.LiteRtLocal -> this // no base URL to reset
        is ProviderSetting.LlamaCppLocal -> this // no base URL to reset
        is ProviderSetting.Codex -> this // no base URL to reset
        is ProviderSetting.Grok -> this // no base URL to reset
        is ProviderSetting.GeminiOAuth -> this // no base URL to reset
    }
}

internal fun ProviderSetting.isUsingDefaultBaseUrl(): Boolean {
    val baseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
        is ProviderSetting.AICore -> return true // no base URL concept
        is ProviderSetting.LiteRtLocal -> return true // no base URL concept
        is ProviderSetting.LlamaCppLocal -> return true // no base URL concept
        is ProviderSetting.Codex -> return true // no base URL concept
        is ProviderSetting.Grok -> return true // no base URL concept
        is ProviderSetting.GeminiOAuth -> return true // no base URL concept
    }
    return baseUrl == defaultBaseUrlForReset()
}

private fun String.convertToTargetBaseUrl(targetDefaultBaseUrl: String): String {
    val sourceUrl = this.toHttpUrlOrNull() ?: return this
    val sourceHost = sourceUrl.host.lowercase()
    if (sourceHost in OFFICIAL_PROVIDER_HOSTS) return targetDefaultBaseUrl
    val targetUrl = targetDefaultBaseUrl.toHttpUrlOrNull() ?: return this
    val convertedPath = sourceUrl.encodedPath.convertToTargetPath(targetUrl.encodedPath)
    return sourceUrl.newBuilder().encodedPath(convertedPath).build().toString()
}

private fun String.convertToTargetPath(targetPath: String): String {
    val source = this.normalizePath()
    val target = targetPath.normalizePath()
    val replaced = when {
        source.lowercase().endsWith(V1_BETA_SUFFIX) -> source.dropLast(V1_BETA_SUFFIX.length) + target
        source.lowercase().endsWith(V1_SUFFIX) -> source.dropLast(V1_SUFFIX.length) + target
        source.isBlank() -> target
        else -> source + target
    }
    return replaced.normalizePath()
}

private fun String.normalizePath(): String {
    val value = this.trim()
    if (value.isEmpty() || value == "/") return ""
    val path = if (value.startsWith("/")) value else "/$value"
    return path.trimEnd('/')
}

private fun String.isValidBaseUrl(): Boolean = this.toHttpUrlOrNull() != null

private const val OPENAI_OFFICIAL_HOST = "api.openai.com"
private const val GOOGLE_OFFICIAL_HOST = "generativelanguage.googleapis.com"
private const val CLAUDE_OFFICIAL_HOST = "api.anthropic.com"
private const val V1_SUFFIX = "/v1"
private const val V1_BETA_SUFFIX = "/v1beta"
private val OFFICIAL_PROVIDER_HOSTS = setOf(
    OPENAI_OFFICIAL_HOST,
    GOOGLE_OFFICIAL_HOST,
    CLAUDE_OFFICIAL_HOST
)

@Composable
private fun ProviderConfigureOpenAI(
    provider: ProviderSetting.OpenAI,
    onEdit: (provider: ProviderSetting.OpenAI) -> Unit
) {
    val toaster = LocalToaster.current

    provider.description()

    AppTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it)) },
        labelText = stringResource(R.string.setting_provider_page_name),
        modifier = Modifier.fillMaxWidth(),
    )

    var keyVisible by remember { mutableStateOf(false) }
    AppTextField(
        value = provider.apiKey,
        onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
        labelText = stringResource(R.string.setting_provider_page_api_key),
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { keyVisible = !keyVisible }) {
                Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = stringResource(if (keyVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password))
            }
        },
    )

    AppTextField(
        value = provider.baseUrl,
        onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
        labelText = stringResource(R.string.setting_provider_page_api_base_url),
        modifier = Modifier.fillMaxWidth(),
        isError = provider.baseUrl.isNotBlank() && !provider.baseUrl.isValidBaseUrl(),
    )

    AppTextField(
        value = if (provider.useResponseApi) provider.responsesPath else provider.chatCompletionsPath,
        onValueChange = {
            onEdit(
                if (provider.useResponseApi) {
                    provider.copy(responsesPath = it.trim())
                } else {
                    provider.copy(chatCompletionsPath = it.trim())
                }
            )
        },
        labelText = stringResource(R.string.setting_provider_page_api_path),
        modifier = Modifier.fillMaxWidth(),
        enabled = !provider.builtIn,
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_enable))
        Switch(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) }
        )
    }

    val responseAPIWarning = stringResource(R.string.setting_provider_page_response_api_warning)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_response_api))
        Switch(
            checked = provider.useResponseApi,
            onCheckedChange = {
                onEdit(provider.copy(useResponseApi = it))
                if (it && provider.baseUrl.toHttpUrlOrNull()?.host != "api.openai.com") {
                    toaster.show(message = responseAPIWarning, type = ToastType.Warning)
                }
            }
        )
    }

    // OpenRouter is the only OpenAI-compatible host where this does anything: it gates
    // the cache_control breakpoints required by Anthropic/Gemini/Qwen models routed
    // through it. Other models on OpenRouter cache automatically regardless.
    if (provider.baseUrl.toHttpUrlOrNull()?.host == "openrouter.ai") {
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(id = R.string.setting_provider_page_claude_prompt_caching),
                modifier = Modifier.weight(1f)
            )
            Checkbox(
                checked = provider.promptCaching,
                onCheckedChange = {
                    onEdit(provider.copy(promptCaching = it))
                }
            )
        }
        OpenRouterRoutingSection(
            routing = provider.routing,
            onChange = { onEdit(provider.copy(routing = it)) },
        )
    }
    // Two places send earlier thinking whatever the switch says; the line under it says when.
    val historyReasoningNote = when {
        provider.useResponseApi -> stringResource(R.string.setting_provider_page_include_history_reasoning_responses)
        provider.baseUrl.toHttpUrlOrNull()?.host?.endsWith("api.deepseek.com") == true ->
            stringResource(R.string.setting_provider_page_include_history_reasoning_deepseek)
        else -> null
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.setting_provider_page_include_history_reasoning))
            historyReasoningNote?.let { note ->
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = provider.includeHistoryReasoning,
            onCheckedChange = { onEdit(provider.copy(includeHistoryReasoning = it)) }
        )
    }
}

@Composable
private fun OpenRouterRoutingSection(
    routing: OpenRouterRouting,
    onChange: (OpenRouterRouting) -> Unit,
) {
    fun listToText(list: List<String>) = list.joinToString(", ")
    fun textToList(text: String) = text.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    Text("OpenRouter routing", style = MaterialTheme.typography.titleSmall)

    // Sort
    val sortOptions = listOf(null, "price", "throughput", "latency")
    val sortLabels = listOf("Auto", "Price", "Throughput", "Latency")
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        sortOptions.forEachIndexed { index, option ->
            AppSegmentedButton(
                shape = SegmentedButtonDefaults.itemShape(index = index, count = sortOptions.size),
                selected = routing.sort == option,
                onClick = { onChange(routing.copy(sort = option)) },
                label = {
                    // Equal-width segments are ~1/4 of the row, so the longest label
                    // ("Throughput") would wrap to two lines and break the pill on
                    // narrow screens. Keep it single-line and shrink to fit instead.
                    Text(
                        sortLabels[index],
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 9.sp,
                            maxFontSize = 14.sp,
                            stepSize = 1.sp,
                        ),
                    )
                },
            )
        }
    }

    AppTextField(
        value = listToText(routing.order),
        onValueChange = { onChange(routing.copy(order = textToList(it))) },
        labelText = "Provider order (slugs, comma-separated)",
        placeholder = { Text("anthropic, google-vertex") },
        modifier = Modifier.fillMaxWidth(),
    )
    AppTextField(
        value = listToText(routing.only),
        onValueChange = { onChange(routing.copy(only = textToList(it))) },
        labelText = "Only these providers",
        modifier = Modifier.fillMaxWidth(),
    )
    AppTextField(
        value = listToText(routing.ignore),
        onValueChange = { onChange(routing.copy(ignore = textToList(it))) },
        labelText = "Ignore these providers",
        modifier = Modifier.fillMaxWidth(),
    )
    AppTextField(
        value = listToText(routing.fallbackModels),
        onValueChange = { onChange(routing.copy(fallbackModels = textToList(it))) },
        labelText = "Fallback models (ids, comma-separated)",
        placeholder = { Text("anthropic/claude-sonnet-4.5, deepseek/deepseek-chat") },
        supportingText = { Text("Tried in order when the primary model is down, rate-limited, or refuses") },
        modifier = Modifier.fillMaxWidth(),
    )

    RoutingToggle("Allow fallbacks beyond the list", routing.allowFallbacks) {
        onChange(routing.copy(allowFallbacks = it))
    }
    RoutingToggle("Require providers to support all parameters", routing.requireParameters) {
        onChange(routing.copy(requireParameters = it))
    }
    RoutingToggle("Block data-collecting providers", routing.dataCollection == "deny") {
        onChange(routing.copy(dataCollection = if (it) "deny" else null))
    }
    RoutingToggle("Zero Data Retention only", routing.zdr) {
        onChange(routing.copy(zdr = it))
    }

    Text(
        "Max price (USD per 1M tokens). Leave empty or tap the clear icon for no price limit.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // Local edit buffers so a partial decimal entry ("0.") isn't snapped away while typing:
    // the parsed Double drives routing, the raw text drives the field.
    var promptPriceText by remember { mutableStateOf(routing.maxPricePrompt?.toString() ?: "") }
    var completionPriceText by remember { mutableStateOf(routing.maxPriceCompletion?.toString() ?: "") }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppTextField(
            value = promptPriceText,
            onValueChange = {
                promptPriceText = it
                onChange(routing.copy(maxPricePrompt = it.toDoubleOrNull()))
            },
            labelText = "Max $/1M prompt",
            singleLine = true,
            trailingIcon = {
                if (promptPriceText.isNotEmpty()) {
                    IconButton(onClick = {
                        promptPriceText = ""
                        onChange(routing.copy(maxPricePrompt = null))
                    }) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.accessibility_clear_text))
                    }
                }
            },
            modifier = Modifier.weight(1f),
        )
        AppTextField(
            value = completionPriceText,
            onValueChange = {
                completionPriceText = it
                onChange(routing.copy(maxPriceCompletion = it.toDoubleOrNull()))
            },
            labelText = "Max $/1M completion",
            singleLine = true,
            trailingIcon = {
                if (completionPriceText.isNotEmpty()) {
                    IconButton(onClick = {
                        completionPriceText = ""
                        onChange(routing.copy(maxPriceCompletion = null))
                    }) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.accessibility_clear_text))
                    }
                }
            },
            modifier = Modifier.weight(1f),
        )
    }

    AppTextField(
        value = listToText(routing.quantizations),
        onValueChange = { onChange(routing.copy(quantizations = textToList(it))) },
        labelText = "Quantizations (e.g. fp8, fp16)",
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RoutingToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ProviderConfigureClaude(
    provider: ProviderSetting.Claude,
    onEdit: (provider: ProviderSetting.Claude) -> Unit
) {
    provider.description()

    // Connection: the three things the server needs, each with the one line that explains it.
    AppCardGroup(modifier = Modifier.fillMaxWidth(), title = stringResource(R.string.setting_provider_section_connection)) {
        item(
            headlineContent = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                    AppTextField(
                        value = provider.name,
                        onValueChange = { onEdit(provider.copy(name = it)) },
                        labelText = stringResource(R.string.setting_provider_page_name),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    var keyVisible by remember { mutableStateOf(false) }
                    AppTextField(
                        value = provider.apiKey,
                        onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
                        labelText = stringResource(R.string.setting_provider_page_api_key),
                        supportingText = { Text(stringResource(R.string.setting_provider_api_key_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { keyVisible = !keyVisible }) {
                                Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = stringResource(if (keyVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password))
                            }
                        },
                    )
                    AppTextField(
                        value = provider.baseUrl,
                        onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
                        labelText = stringResource(R.string.setting_provider_page_api_base_url),
                        supportingText = { Text(stringResource(R.string.setting_provider_base_url_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = provider.baseUrl.isNotBlank() && !provider.baseUrl.isValidBaseUrl(),
                    )
                }
            },
        )
    }

    AppCardGroup(modifier = Modifier.fillMaxWidth(), title = stringResource(R.string.setting_provider_section_behaviour)) {
        row(
            title = R.string.setting_provider_page_enable,
            subtitle = R.string.setting_provider_enable_hint,
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
        )
        // Thinking dialect: third-party Anthropic-compatible hosts need the
        // classic enabled+budget_tokens shape; gateways never silently inherit adaptive.
        val dialects = listOf("auto", "adaptive", "classic")
        item(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_claude_thinking_dialect)) },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.setting_provider_thinking_dialect_hint))
                    AppTabs(
                        tabs = listOf(
                            stringResource(R.string.setting_provider_page_claude_dialect_auto),
                            stringResource(R.string.setting_provider_page_claude_dialect_adaptive),
                            stringResource(R.string.setting_provider_page_claude_dialect_classic),
                        ),
                        selectedIndex = dialects.indexOf(provider.thinkingDialect).coerceAtLeast(0),
                        onSelect = { onEdit(provider.copy(thinkingDialect = dialects[it])) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        )
        row(
            title = R.string.setting_provider_page_claude_prompt_caching,
            subtitle = R.string.setting_provider_prompt_caching_hint,
            checked = provider.promptCaching,
            onCheckedChange = { onEdit(provider.copy(promptCaching = it)) },
        )
        if (provider.promptCaching) {
            val ttls = ClaudePromptCacheTtl.entries
            item(
                headlineContent = { Text(stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl)) },
                supportingContent = {
                    AppTabs(
                        tabs = ttls.map { ttl ->
                            when (ttl) {
                                ClaudePromptCacheTtl.FIVE_MINUTES -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_5m)
                                ClaudePromptCacheTtl.MIXED -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_mixed)
                                ClaudePromptCacheTtl.ONE_HOUR -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_1h)
                            }
                        },
                        selectedIndex = ttls.indexOf(provider.promptCacheTtl).coerceAtLeast(0),
                        onSelect = { onEdit(provider.copy(promptCacheTtl = ttls[it])) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                },
            )
        }
    }
}

@Composable
private fun ProviderConfigureGoogle(
    provider: ProviderSetting.Google,
    onEdit: (provider: ProviderSetting.Google) -> Unit
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val serviceAccountJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        try {
            val content = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()
                ?.readText()
                ?: return@rememberLauncherForActivityResult
            val json = Json.parseToJsonElement(content).jsonObject
            onEdit(
                provider.copy(
                    projectId = json["project_id"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.projectId,
                    serviceAccountEmail = json["client_email"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.serviceAccountEmail,
                    privateKey = json["private_key"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.privateKey,
                )
            )
            toaster.show("Service account imported", type = ToastType.Success)
        } catch (e: Exception) {
            toaster.show("Failed to import: ${e.message}", type = ToastType.Error)
        }
    }

    provider.description()

    AppTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it)) },
        labelText = stringResource(R.string.setting_provider_page_name),
        modifier = Modifier.fillMaxWidth(),
    )

    if (!(provider.vertexAI && provider.useServiceAccount)) {
        var keyVisible by remember { mutableStateOf(false) }
        AppTextField(
            value = provider.apiKey,
            onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_api_key),
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { keyVisible = !keyVisible }) {
                    Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = stringResource(if (keyVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password))
                }
            },
        )
    }

    if (!provider.vertexAI) {
        AppTextField(
            value = provider.baseUrl,
            onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_api_base_url),
            modifier = Modifier.fillMaxWidth(),
            isError = provider.baseUrl.isNotBlank() && (
                !provider.baseUrl.isValidBaseUrl() || !provider.baseUrl.endsWith("/v1beta")
                ),
            supportingText = if (!provider.baseUrl.endsWith("/v1beta")) {
                { Text("The base URL usually ends with `/v1beta`") }
            } else null,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_enable))
        Switch(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) }
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_vertex_ai))
        Switch(
            checked = provider.vertexAI,
            onCheckedChange = { onEdit(provider.copy(vertexAI = it)) }
        )
    }

    if (provider.vertexAI) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.setting_provider_page_use_service_account))
            Switch(
                checked = provider.useServiceAccount,
                onCheckedChange = { onEdit(provider.copy(useServiceAccount = it)) }
            )
        }
    }

    if (provider.vertexAI && provider.useServiceAccount) {
        AppSecondaryButton(
            onClick = { serviceAccountJsonLauncher.launch(arrayOf("application/json", "*/*")) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.setting_provider_page_import_service_account_json))
        }

        AppTextField(
            value = provider.serviceAccountEmail,
            onValueChange = { onEdit(provider.copy(serviceAccountEmail = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_service_account_email),
            modifier = Modifier.fillMaxWidth(),
        )

        var privateKeyVisible by remember { mutableStateOf(false) }
        AppTextField(
            value = provider.privateKey,
            onValueChange = { onEdit(provider.copy(privateKey = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_private_key),
            modifier = Modifier.fillMaxWidth(),
            maxLines = 6,
            minLines = 3,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
            visualTransformation = if (privateKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { privateKeyVisible = !privateKeyVisible }) {
                    Icon(if (privateKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = stringResource(if (privateKeyVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password))
                }
            },
        )

        AppTextField(
            value = provider.location,
            onValueChange = { onEdit(provider.copy(location = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_location),
            modifier = Modifier.fillMaxWidth(),
        )

        AppTextField(
            value = provider.projectId,
            onValueChange = { onEdit(provider.copy(projectId = it.trim())) },
            labelText = stringResource(R.string.setting_provider_page_project_id),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ColumnScope.ProviderConfigureAICore(
    provider: ProviderSetting.AICore,
    onEdit: (provider: ProviderSetting.AICore) -> Unit,
) {
    provider.description()

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
        )
    }

    AppTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        labelText = stringResource(id = R.string.setting_provider_page_name),
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
    )

    // Release-stage radio. PREVIEW pulls a higher-quality but more flappy build of Gemini
    // Nano; STABLE is the default.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.setting_provider_aicore_release_stage), modifier = Modifier.weight(1f))
        SingleChoiceSegmentedButtonRow {
            val stages = me.rerere.ai.provider.AICoreReleaseStage.entries
            stages.forEachIndexed { index, stage ->
                AppSegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = stages.size),
                    label = { Text(stage.name) },
                    selected = provider.releaseStage == stage,
                    onClick = { onEdit(provider.copy(releaseStage = stage)) },
                )
            }
        }
    }

    Text(
        text = stringResource(R.string.setting_provider_aicore_status_help),
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ColumnScope.ProviderConfigureLiteRT(
    provider: ProviderSetting.LiteRtLocal,
    onEdit: (ProviderSetting.LiteRtLocal) -> Unit,
) {
    val vm = koinViewModel<SettingLocalLlmViewModel>(
        key = "configure-${LocalRuntime.LiteRT.displayName}",
        parameters = { parametersOf(LocalRuntime.LiteRT) },
    )
    val downloadProgress by vm.downloadProgress.collectAsStateWithLifecycle()
    val errorMessage by vm.errorMessage.collectAsStateWithLifecycle()
    val cpuDecision by vm.cpuDecision.collectAsStateWithLifecycle()
    val acceleratorStatus by vm.acceleratorStatus.collectAsStateWithLifecycle()
    val maxNumTokensOverride by vm.maxNumTokensOverride.collectAsStateWithLifecycle()
    val crashRecoveryAccel by vm.crashRecoveryAccelerator.collectAsStateWithLifecycle()
    val installedModelFiles by vm.installedModelFiles.collectAsStateWithLifecycle()
    val visionUnavailableSet by vm.visionUnavailableSet.collectAsStateWithLifecycle()
    val perfTelemetry by vm.perfTelemetry.collectAsStateWithLifecycle()

    provider.description()

    // Friendly post-crash banner. Default tone is "we handled it", not "panic".
    crashRecoveryAccel?.let { accel ->
        AppCard(
            onClick = { vm.dismissCrashRecovery() },
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentPadding = PaddingValues(12.dp),
        ) {
            Text(
                text = stringResource(R.string.local_llm_crash_recovery_format, accel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
        )
    }

    AppTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        labelText = stringResource(id = R.string.setting_provider_page_name),
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
    )

    // Installed model count — model management is on the Models tab (page 1).
    Text(
        text = stringResource(R.string.local_llm_installed_models_count, provider.models.size),
        style = MaterialTheme.typography.bodySmall,
    )

    // URL install field — paste an HF URL, hit Install.
    var manualUrl by remember { mutableStateOf("") }
    AppTextField(
        value = manualUrl,
        onValueChange = { manualUrl = it },
        labelText = stringResource(R.string.local_llm_install_url_label),
        supportingText = { Text(stringResource(R.string.local_llm_install_url_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppPrimaryButton(
            onClick = {
                vm.startManualDownload(manualUrl)
                manualUrl = ""
            },
            enabled = manualUrl.isNotBlank() && downloadProgress == null,
        ) {
            Text(stringResource(R.string.local_llm_install_url_action))
        }
        AppSecondaryButton(
            onClick = { vm.startDefaultDownload() },
            enabled = downloadProgress == null,
        ) {
            Text(stringResource(R.string.local_llm_download_default))
        }
    }

    // Manage installed files — rename or delete each downloaded .litertlm.
    if (provider.models.isNotEmpty()) {
        Text(
            stringResource(R.string.local_llm_manage_files_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 8.dp),
        )
        provider.models.forEach { model ->
            InstalledModelRow(
                model = model,
                visionUnavailable = model.modelId in visionUnavailableSet,
                // After a native crash inside liblitertlm we suppress the Re-try
                // vision button: re-trying immediately is what just crashed the app.
                // The user dismisses the crash banner (above) when they want to opt
                // back in to taking that risk; the button reappears.
                allowVisionRetry = crashRecoveryAccel == null,
                perfSample = perfTelemetry[model.modelId],
                onRename = { newName -> vm.renameModel(model.modelId, newName) },
                onDelete = { vm.deleteModel(model.modelId) },
                onRetryVision = { vm.retryVisionEncoder(model.modelId) },
            )
        }
    }

    // Recommended-models curated picker. Sourced from Google AI Edge Gallery's allowlist
    // (LiteRtCatalog.ENTRIES). Per-entry Install button calls the same startManualDownload
    // path the URL-paste field uses, so the install flow is identical.
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        Text(
            stringResource(R.string.local_llm_catalog_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(R.string.local_llm_catalog_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LiteRtCatalog.ENTRIES.forEach { entry ->
            LiteRtCatalogEntryCard(
                entry = entry,
                installed = entry.modelFile in installedModelFiles,
                downloadInProgress = downloadProgress != null,
                // Pass the catalog checksum so ModelInstall can
                // verify the bytes and delete the partial on mismatch.
                onInstall = { vm.startManualDownload(entry.resolveUrl(), entry.sha256) },
            )
        }
    }

    // What the engine runs on, and why when it is the CPU: the user's switch, a GPU crash
    // detected at launch, the chip's default, or a GPU that could not start on the last load.
    // "Try GPU again" whenever the CPU is in use and the user did not choose it.
    acceleratorStatus?.let { status ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                liteRtStatusText(status),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (status.canRetryGpu) {
                AppSecondaryButton(onClick = { vm.tryGpuAgain() }) {
                    Text(stringResource(R.string.local_llm_try_gpu_again))
                }
            }
        }
    }

    // The user's own GPU switch. Its default is device-dependent (GPU everywhere except the
    // Google Tensor crash class, see AcceleratorProbe.defaultForceCpu), and a GPU crash
    // detected at launch turns it off until the user turns it back on or taps "Try GPU again".
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                stringResource(R.string.local_llm_try_gpu_label),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                stringResource(R.string.local_llm_try_gpu_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = !cpuDecision.forceCpu,
            onCheckedChange = { wantGpu -> vm.setForceCpu(!wantGpu) },
        )
    }

    // Max-context override. Lets users push capable models (Gemma 4 E2B = 32k) past
    // Gallery's curated defaults — the model's underlying KV cache size is still the
    // hard ceiling (Qwen `ekv4096` rejects values above 4096 regardless of this).
    var maxTokensInput by remember(maxNumTokensOverride) {
        mutableStateOf(maxNumTokensOverride?.toString() ?: "")
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.local_llm_max_tokens_label),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            stringResource(R.string.local_llm_max_tokens_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppTextField(
                value = maxTokensInput,
                onValueChange = { newValue ->
                    // Accept digits-only input; empty string = use curated default.
                    if (newValue.isEmpty() || newValue.all { it.isDigit() }) {
                        maxTokensInput = newValue
                        val parsed = newValue.toIntOrNull()?.takeIf { it in 1..131072 }
                        vm.setMaxNumTokensOverride(parsed)
                    }
                },
                placeholder = {
                    Text(stringResource(R.string.local_llm_max_tokens_placeholder))
                },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            AppSecondaryButton(
                onClick = {
                    maxTokensInput = ""
                    vm.setMaxNumTokensOverride(null)
                },
                enabled = maxNumTokensOverride != null,
            ) {
                Text(stringResource(R.string.local_llm_max_tokens_reset))
            }
        }
    }

    // Download progress indicator.
    downloadProgress?.let { progress ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (progress.totalBytes != null && progress.totalBytes > 0) {
                LinearProgressIndicator(
                    progress = { progress.percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                text = stringResource(R.string.local_llm_download_progress, progress.percent),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }

    // Error text + optional "Delete model" action when a model file is the likely culprit.
    errorMessage?.let { msg ->
        Text(
            text = stringResource(R.string.local_llm_status_error_format, msg),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        // If there are installed models, offer to delete them so the user can clear a
        // broken file (e.g. wrong runtime version) without navigating away.
        if (provider.models.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                provider.models.forEach { model ->
                    AppSecondaryButton(onClick = { vm.deleteModel(model.modelId) }) {
                        Text(
                            text = stringResource(R.string.local_llm_delete_model) +
                                if (provider.models.size > 1) " ${model.modelId}" else "",
                        )
                    }
                }
            }
        }
    }
}

/** The LiteRT status line ("Runs on: ..."). The Doctor's net.litert_accel row uses the same strings. */
@Composable
private fun liteRtStatusText(status: AcceleratorStatus): String = when (status.kind) {
    AcceleratorStatus.Kind.GPU_IN_USE -> stringResource(R.string.local_llm_runs_on_gpu)
    AcceleratorStatus.Kind.GPU_NEXT_LOAD -> stringResource(R.string.local_llm_runs_on_gpu_next_load)
    AcceleratorStatus.Kind.CPU_USER -> stringResource(R.string.local_llm_runs_on_cpu_user)
    AcceleratorStatus.Kind.CPU_DEFAULT -> stringResource(R.string.local_llm_runs_on_cpu_default)
    AcceleratorStatus.Kind.CPU_CRASH -> stringResource(
        R.string.local_llm_runs_on_cpu_crash,
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(java.util.Date(status.decision.crash?.atMs ?: 0L)),
    )
    AcceleratorStatus.Kind.CPU_GPU_FAILED -> stringResource(
        R.string.local_llm_runs_on_cpu_gpu_failed,
        status.gpuInitFailure?.reason.orEmpty(),
    )
}

@Composable
private fun ColumnScope.ProviderConfigureLlamaCpp(
    provider: ProviderSetting.LlamaCppLocal,
    onEdit: (ProviderSetting.LlamaCppLocal) -> Unit,
) {
    val vm = koinViewModel<SettingLocalLlmViewModel>(
        key = "configure-${LocalRuntime.LlamaCpp.displayName}",
        parameters = { parametersOf(LocalRuntime.LlamaCpp) },
    )
    val downloadProgress by vm.downloadProgress.collectAsStateWithLifecycle()
    val errorMessage by vm.errorMessage.collectAsStateWithLifecycle()
    val installedModelFiles by vm.installedModelFiles.collectAsStateWithLifecycle()
    val contextCaps by vm.contextCaps.collectAsStateWithLifecycle()
    val pinThreads by vm.pinThreads.collectAsStateWithLifecycle()
    val checkpoints by vm.checkpoints.collectAsStateWithLifecycle()
    val savedStarts by vm.savedStarts.collectAsStateWithLifecycle()
    val speedSamples by vm.speedSamples.collectAsStateWithLifecycle()
    val loadFacts by vm.llamaCppLoadFactsByModel.collectAsStateWithLifecycle()
    val speedTest by vm.speedTest.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val deviceMemoryBytes = remember { MemoryGuard.deviceTotalMemoryBytes(context) }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val fileName = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) cursor.getString(nameIndex) else null
            } else null
        } ?: uri.lastPathSegment ?: "model.gguf"
        val inputStream = context.contentResolver.openInputStream(uri) ?: return@rememberLauncherForActivityResult
        vm.installPickedFile(inputStream, fileName)
    }

    provider.description()

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
        )
    }

    AppTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        labelText = stringResource(id = R.string.setting_provider_page_name),
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
    )

    // Installed model count — model management is on the Models tab (page 1).
    Text(
        text = stringResource(R.string.local_llm_installed_models_count, provider.models.size),
        style = MaterialTheme.typography.bodySmall,
    )

    // Install a GGUF the user already has on-device, via the storage file picker.
    AppSecondaryButton(
        onClick = { filePicker.launch(arrayOf("application/octet-stream")) },
        enabled = downloadProgress == null,
    ) {
        Text(stringResource(R.string.local_llm_llamacpp_import_action))
    }

    // Manage installed files — rename or delete each downloaded GGUF.
    if (provider.models.isNotEmpty()) {
        Text(
            stringResource(R.string.local_llm_manage_files_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 8.dp),
        )
        provider.models.forEach { model ->
            val facts = loadFacts[model.modelId]
            InstalledModelRow(
                model = model,
                // llama.cpp is CPU-only with no vision support in this build (vision and
                // mmproj are a spec non-goal) — there is no vision encoder that could
                // fail, so this row never shows the vision caption or retry button.
                visionUnavailable = false,
                allowVisionRetry = false,
                // llama.cpp keeps its speeds as speed samples, shown in the details below.
                perfSample = null,
                onRename = { newName -> vm.renameModel(model.modelId, newName) },
                onDelete = { vm.deleteModel(model.modelId) },
                onRetryVision = {},
                details = {
                    val test = speedTest
                    me.rerere.rikkahub.ui.pages.setting.locallm.LlamaCppModelDetails(
                        facts = facts,
                        speed = me.rerere.rikkahub.ui.pages.setting.locallm.llamaCppSpeedOf(speedSamples, model.modelId, facts),
                        cap = contextCaps[model.modelId],
                        deviceMemoryBytes = deviceMemoryBytes,
                        speedTest = test?.takeIf { it.modelId == model.modelId },
                        otherTestRunning = test is SettingLocalLlmViewModel.SpeedTestState.Running,
                        onTestSpeed = { vm.testSpeed(model.modelId) },
                        onCancelSpeedTest = { vm.cancelSpeedTest() },
                    )
                },
            )
        }
    }

    // A model whose load the app did not survive (Android stopped it for memory, or it crashed)
    // now starts one context size smaller (set by the launch sweep): a banner each, saying what
    // happened, with a way back to the full size.
    contextCaps.forEach { (fileName, cap) ->
        me.rerere.rikkahub.ui.pages.setting.locallm.LlamaCppCapBanner(fileName, cap, onClear = { vm.clearContextCap(fileName) })
    }

    me.rerere.rikkahub.ui.pages.setting.locallm.LlamaCppAdvancedSection(
        pinThreads = pinThreads,
        checkpoints = checkpoints,
        fastCores = me.rerere.llamacpp.FastCores.onThisDevice,
        onPinThreads = vm::setPinThreads,
        onCheckpoints = vm::setCheckpoints,
        savedStarts = savedStarts,
        onSavedStarts = vm::setSavedStarts,
    )

    // Curated GGUF picker (LlamaCppCatalog.ENTRIES). Per-entry Install button calls the
    // same startManualDownload path the LiteRT catalog uses below, so the install flow
    // (and the progress/error reporting at the bottom of this tile) is identical.
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        Text(
            stringResource(R.string.local_llm_llamacpp_catalog_title),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(R.string.local_llm_llamacpp_catalog_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LlamaCppCatalog.ENTRIES.forEach { entry ->
            LlamaCppCatalogEntryCard(
                entry = entry,
                installed = entry.file in installedModelFiles,
                downloadInProgress = downloadProgress != null,
                // Pass the catalog checksum so ModelInstall can
                // verify the bytes and delete the partial on mismatch.
                onInstall = { vm.startManualDownload(entry.resolveUrl(), entry.sha256) },
                reclaimableBytes = vm::llamaCppReclaimableBytes,
            )
        }
    }

    // HuggingFace search: the public, unauthenticated model API filtered to GGUF repos. A
    // chosen file installs through the same startManualDownload path as the URL field and
    // the curated catalog above, so download/resume/magic-byte behaviour is identical.
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        Text(
            stringResource(R.string.local_llm_hf_search_title),
            style = MaterialTheme.typography.titleSmall,
        )

        var hfQuery by remember { mutableStateOf("") }
        val hfSearchResults by vm.hfSearchResults.collectAsStateWithLifecycle()
        val hfSearchInProgress by vm.hfSearchInProgress.collectAsStateWithLifecycle()
        val hfSearchAnswered by vm.hfSearchAnswered.collectAsStateWithLifecycle()
        val hfSelectedRepoId by vm.hfSelectedRepoId.collectAsStateWithLifecycle()
        val hfSelectedRepoFiles by vm.hfSelectedRepoFiles.collectAsStateWithLifecycle()

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppTextField(
                value = hfQuery,
                onValueChange = { hfQuery = it },
                labelText = stringResource(R.string.local_llm_hf_search_placeholder),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            AppPrimaryButton(
                onClick = { vm.searchHuggingFace(hfQuery) },
                enabled = !hfSearchInProgress && hfQuery.isNotBlank(),
            ) {
                Text(stringResource(R.string.local_llm_hf_search_action))
            }
        }

        if (hfSearchInProgress) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        val selectedRepoId = hfSelectedRepoId
        if (selectedRepoId == null) {
            if (hfSearchAnswered && !hfSearchInProgress && hfQuery.isNotBlank() && hfSearchResults.isEmpty()) {
                Text(
                    stringResource(R.string.local_llm_hf_search_no_results),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            hfSearchResults.forEach { repo ->
                AppCard(
                    onClick = { vm.selectHuggingFaceRepo(repo.id) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentPadding = PaddingValues(12.dp),
                ) {
                    Text(repo.id, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.local_llm_hf_downloads_format, repo.downloads),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            AppQuietButton(onClick = { vm.clearHuggingFaceSelection() }) {
                Text(stringResource(R.string.local_llm_hf_back_to_results))
            }
            when (val filesResult = hfSelectedRepoFiles) {
                null -> Text(
                    stringResource(R.string.local_llm_hf_loading_files),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                is HuggingFaceModelSearch.FilesResult.RequiresAccess -> Text(
                    stringResource(R.string.local_llm_hf_requires_access),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )

                is HuggingFaceModelSearch.FilesResult.Error -> Text(
                    stringResource(R.string.local_llm_hf_files_error_format, filesResult.message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )

                is HuggingFaceModelSearch.FilesResult.Files -> if (filesResult.entries.isEmpty()) {
                    Text(
                        stringResource(R.string.local_llm_hf_no_gguf_files),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    filesResult.entries.forEach { file ->
                        HuggingFaceFileRow(
                            fileName = file.fileName,
                            sizeBytes = file.sizeBytes,
                            installed = file.fileName in installedModelFiles,
                            downloadInProgress = downloadProgress != null,
                            onInstall = { vm.installFromHuggingFace(selectedRepoId, file.fileName) },
                            reclaimableBytes = vm::llamaCppReclaimableBytes,
                        )
                    }
                }
            }
        }
    }

    // Download progress indicator.
    downloadProgress?.let { progress ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (progress.totalBytes != null && progress.totalBytes > 0) {
                LinearProgressIndicator(
                    progress = { progress.percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                text = stringResource(R.string.local_llm_download_progress, progress.percent),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }

    // Error text.
    errorMessage?.let { msg ->
        Text(
            text = stringResource(R.string.local_llm_status_error_format, msg),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun HuggingFaceFileRow(
    fileName: String,
    sizeBytes: Long,
    installed: Boolean,
    downloadInProgress: Boolean,
    onInstall: () -> Unit,
    /** What the model loaded now holds in memory, which a load gives back first. */
    reclaimableBytes: () -> Long = { 0L },
) {
    val context = LocalContext.current
    var installWarning by remember { mutableStateOf<MemoryGuard.InstallWarning?>(null) }
    installWarning?.let { warning ->
        me.rerere.rikkahub.ui.pages.setting.locallm.InstallWarningDialog(
            warning = warning,
            onInstallAnyway = {
                installWarning = null
                onInstall()
            },
            onDismiss = { installWarning = null },
        )
    }
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentPadding = PaddingValues(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(fileName, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = String.format(
                        java.util.Locale.US,
                        stringResource(R.string.local_llm_hf_file_size_gb_format),
                        sizeBytes / 1_000_000_000.0,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (installed) {
                Text(
                    text = stringResource(R.string.local_llm_catalog_installed),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                AppPrimaryButton(
                    // A file the phone's memory may not hold asks first; it has no catalog minimum.
                    onClick = {
                        installWarning = me.rerere.rikkahub.ui.pages.setting.locallm.installWarningNow(context, sizeBytes, null, reclaimableBytes())
                        if (installWarning == null) onInstall()
                    },
                    enabled = !downloadInProgress,
                ) {
                    Text(stringResource(R.string.local_llm_catalog_install))
                }
            }
        }
    }
}

@Composable
internal fun LlamaCppCatalogEntryCard(
    entry: LlamaCppCatalogEntry,
    installed: Boolean,
    downloadInProgress: Boolean,
    onInstall: () -> Unit,
    /** What the model loaded now holds in memory, which a load gives back first. */
    reclaimableBytes: () -> Long = { 0L },
) {
    val context = LocalContext.current
    var installWarning by remember { mutableStateOf<MemoryGuard.InstallWarning?>(null) }
    installWarning?.let { warning ->
        me.rerere.rikkahub.ui.pages.setting.locallm.InstallWarningDialog(
            warning = warning,
            onInstallAnyway = {
                installWarning = null
                onInstall()
            },
            onDismiss = { installWarning = null },
        )
    }
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentPadding = PaddingValues(12.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                entry.displayName,
                style = MaterialTheme.typography.titleSmall,
            )

            Text(
                entry.repo,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (entry.tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    entry.tags.forEach { tag ->
                        val labelRes = when (tag) {
                            "thinking" -> R.string.local_llm_catalog_tag_thinking
                            "tools" -> R.string.local_llm_catalog_tag_tools
                            else -> null
                        }
                        val label = labelRes?.let { stringResource(it) } ?: tag
                        SuggestionChip(
                            onClick = {},
                            enabled = false,
                            label = {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                disabledContainerColor = MaterialTheme.colorScheme.surface,
                                disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }

            if (entry.languages.isNotEmpty()) {
                // The model card's languages, named in the app's language, so whether a model
                // speaks the user's is clear before a multi-gigabyte download.
                val displayLocale = LocalConfiguration.current.locales[0]
                Text(
                    text = stringResource(
                        R.string.local_llm_catalog_languages_format,
                        entry.languages.joinToString(", ") { tag ->
                            java.util.Locale.forLanguageTag(tag).getDisplayLanguage(displayLocale)
                        },
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = String.format(
                    java.util.Locale.US,
                    stringResource(R.string.local_llm_catalog_size_format),
                    entry.sizeBytes / 1_000_000_000.0,
                    entry.minMemGb,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (installed) {
                    Text(
                        text = stringResource(R.string.local_llm_catalog_installed),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    AppPrimaryButton(
                        // Below the catalog's memory minimum, or bigger than the memory free now:
                        // the owner is asked first, and may install anyway.
                        onClick = {
                            installWarning = me.rerere.rikkahub.ui.pages.setting.locallm.installWarningNow(
                                context, entry.sizeBytes, entry.minMemGb, reclaimableBytes(),
                            )
                            if (installWarning == null) onInstall()
                        },
                        enabled = !downloadInProgress,
                    ) {
                        Text(stringResource(R.string.local_llm_catalog_install))
                    }
                }
            }
        }
    }
}

@Composable
private fun LiteRtCatalogEntryCard(
    entry: LiteRtCatalogEntry,
    installed: Boolean,
    downloadInProgress: Boolean,
    onInstall: () -> Unit,
) {
    // minDeviceMemoryGb used to be display-only. It is now a hard
    // gate at the install/load decision, with one explicit "load anyway" confirmation that
    // persists a per-file bypass; the runtime's MemoryGuard stays a hard error otherwise.
    val context = LocalContext.current
    val localRuntimePreferences: LocalRuntimePreferences = koinInject()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val deviceMemoryGb = remember { MemoryGuard.deviceTotalMemoryGb(context) }
    val belowMinimum = entry.minDeviceMemoryGb > deviceMemoryGb
    var showMemoryConfirm by remember { mutableStateOf(false) }

    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentPadding = PaddingValues(12.dp),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    entry.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (entry.recommended) {
                    Text(
                        text = stringResource(R.string.local_llm_catalog_recommended),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            Text(
                entry.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )

            if (entry.tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    entry.tags.forEach { tag ->
                        val labelRes = when (tag) {
                            "multimodal" -> R.string.local_llm_catalog_tag_multimodal
                            "thinking" -> R.string.local_llm_catalog_tag_thinking
                            "speculative-decoding" -> R.string.local_llm_catalog_tag_speculative
                            else -> null
                        }
                        val label = labelRes?.let { stringResource(it) } ?: tag
                        SuggestionChip(
                            onClick = {},
                            enabled = false,
                            label = {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                            colors = SuggestionChipDefaults.suggestionChipColors(
                                disabledContainerColor = MaterialTheme.colorScheme.surface,
                                disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }

            Text(
                text = String.format(
                    java.util.Locale.US,
                    stringResource(R.string.local_llm_catalog_size_format),
                    entry.sizeBytes / 1_000_000_000.0,
                    entry.minDeviceMemoryGb,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (installed) {
                    Text(
                        text = stringResource(R.string.local_llm_catalog_installed),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    AppPrimaryButton(
                        onClick = {
                            // P1.2.2 - a model below the device's memory floor needs an
                            // explicit confirmation; the runtime gate stays a hard error
                            // until this file is in the per-file bypass set.
                            if (belowMinimum) showMemoryConfirm = true else onInstall()
                        },
                        enabled = !downloadInProgress,
                    ) {
                        Text(stringResource(R.string.local_llm_catalog_install))
                    }
                }
            }
        }
    }

    if (showMemoryConfirm) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showMemoryConfirm = false },
            title = { Text(stringResource(R.string.local_llm_memory_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.local_llm_memory_confirm_body,
                        entry.minDeviceMemoryGb,
                        deviceMemoryGb,
                    )
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        showMemoryConfirm = false
                        // Persist the per-file bypass BEFORE starting the install so a load
                        // right after the download does not hit the hard gate again.
                        scope.launch {
                            runCatching {
                                localRuntimePreferences.setOversizedAllowed(
                                    me.rerere.locallm.LocalRuntime.LiteRT,
                                    entry.modelFile,
                                )
                            }
                        }
                        onInstall()
                    },
                ) {
                    Text(stringResource(R.string.local_llm_memory_confirm_load_anyway))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showMemoryConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun InstalledModelRow(
    model: Model,
    visionUnavailable: Boolean,
    allowVisionRetry: Boolean,
    perfSample: me.rerere.locallm.LocalRuntimePreferences.PerfSample?,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onRetryVision: () -> Unit,
    /** What a runtime shows under the model's name about how it runs (llama.cpp's card). */
    details: (@Composable () -> Unit)? = null,
) {
    var renaming by remember { mutableStateOf(false) }
    var renameText by remember(model.id) { mutableStateOf(model.displayName) }
    var confirmDelete by remember { mutableStateOf(false) }

    if (renaming) {
        AppTextField(
            value = renameText,
            onValueChange = { renameText = it },
            labelText = stringResource(R.string.local_llm_rename_label),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            AppQuietButton(onClick = { renaming = false }) {
                Text(stringResource(R.string.cancel))
            }
            Spacer(Modifier.weight(1f))
            AppPrimaryButton(
                onClick = {
                    onRename(renameText)
                    renaming = false
                },
                enabled = renameText.isNotBlank() && renameText != model.displayName,
            ) {
                Text(stringResource(R.string.local_llm_rename_save))
            }
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(model.displayName, style = MaterialTheme.typography.bodyMedium)
                Text(
                    model.modelId,
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalContentColor.current.copy(alpha = 0.6f),
                )
                if (visionUnavailable) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.local_llm_vision_unavailable_caption),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (allowVisionRetry) {
                            AppQuietButton(
                                onClick = onRetryVision,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    stringResource(R.string.local_llm_vision_retry),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
                perfSample?.let { sample ->
                    Text(
                        text = stringResource(
                            R.string.local_llm_perf_telemetry_format,
                            sample.prefillTps,
                            sample.decodeTps,
                        ) + if (sample.specDecodingEngaged) " · " +
                            stringResource(R.string.local_llm_spec_decoding_engaged_short)
                        else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalContentColor.current.copy(alpha = 0.7f),
                    )
                }
                details?.invoke()
            }
            IconButton(onClick = { renaming = true }) {
                Icon(HugeIcons.Edit01, stringResource(R.string.local_llm_rename))
            }
            IconButton(onClick = { confirmDelete = true }) {
                Icon(HugeIcons.Delete01, stringResource(R.string.local_llm_delete))
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.local_llm_delete_confirm_title)) },
            text = { Text(stringResource(R.string.local_llm_delete_confirm_message, model.displayName)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) {
                    Text(stringResource(R.string.local_llm_delete))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
