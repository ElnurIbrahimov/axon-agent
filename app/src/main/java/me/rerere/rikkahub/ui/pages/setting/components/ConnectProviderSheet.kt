package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.metadata.withMetadataFor
import me.rerere.rikkahub.data.ai.providers.ApiFormat
import me.rerere.rikkahub.data.ai.providers.ConnectPlan
import me.rerere.rikkahub.data.ai.providers.KnownService
import me.rerere.rikkahub.data.ai.providers.ProviderDetector
import me.rerere.rikkahub.data.ai.providers.ProviderProbe
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.pages.setting.enrichCapabilities
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/** Chat models are ticked for him when the list is short enough to read; a long list starts empty. */
private const val PRESELECT_LIMIT = 25

private sealed interface ConnectStep {
    data object Paste : ConnectStep
    data object PickService : ConnectStep
    data object OtherServer : ConnectStep
    data class Checking(val name: String) : ConnectStep
    data class Connected(
        val plan: ConnectPlan,
        val provider: ProviderSetting,
        val models: List<Model>,
        val keyVerified: Boolean = true,
        val modelsError: String? = null,
    ) : ConnectStep
    data class Failed(val name: String, val result: ProviderProbe.Result) : ConnectStep
}

/**
 * "Connect a provider": paste a key or an address, the app works out the service and format,
 * checks the key on that service only, lists its models and saves the row (filling the
 * built-in one when the service is catalogued). The old form stays as "Set up manually".
 */
@Composable
fun ConnectProviderSheet(
    providers: List<ProviderSetting>,
    onDismiss: () -> Unit,
    onSave: (ProviderSetting) -> Unit,
    onManual: () -> Unit,
) {
    val client = koinInject<OkHttpClient>()
    val providerManager = koinInject<ProviderManager>()
    val probe = remember(client, providerManager) { ProviderProbe(client, providerManager) }
    val services = remember { ProviderDetector.servicesFrom(DEFAULT_PROVIDERS) }
    val scope = rememberCoroutineScope()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    var step by remember { mutableStateOf<ConnectStep>(ConnectStep.Paste) }
    var input by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }

    fun run(plan: ConnectPlan, apiKey: String) {
        key = apiKey.trim()
        step = ConnectStep.Checking(plan.name)
        job = scope.launch {
            val result = probe.probe(plan.name, plan.bases, key, plan.formats, plan.builtInId ?: Uuid.random())
            step = if (result is ProviderProbe.Result.Connected) {
                val models = result.models
                    .map { it.enrichCapabilities().withMetadataFor(result.provider) }
                    .sortedBy { it.modelId }
                ConnectStep.Connected(plan, result.provider, models, result.keyVerified, result.modelsError)
            } else {
                ConnectStep.Failed(plan.name, result)
            }
        }
    }

    fun runAddress(text: String, apiKey: String) {
        val plan = ProviderDetector.planForAddress(text, services)
        if (plan == null) {
            step = ConnectStep.Failed(text.trim(), ProviderProbe.Result.NothingThere)
        } else {
            run(plan, apiKey)
        }
    }

    AppBottomSheet(
        onDismissRequest = {
            job?.cancel()
            onDismiss()
        },
        sheetState = sheetState,
        sheetGesturesEnabled = false,
        dragHandle = {
            IconButton(onClick = {
                job?.cancel()
                scope.launch {
                    sheetState.hide()
                    onDismiss()
                }
            }) {
                Icon(HugeIcons.ArrowDown01, null)
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val current = step) {
                ConnectStep.Paste -> PasteStep(
                    input = input,
                    onInput = { input = it },
                    key = key,
                    onKey = { key = it },
                    onContinue = {
                        val text = input.trim()
                        if (ProviderDetector.looksLikeAddress(text)) {
                            runAddress(text, key)
                        } else {
                            val service = ProviderDetector.serviceNameForKey(text)
                                ?.let { name -> services.firstOrNull { it.name == name } }
                            if (service != null) {
                                run(ProviderDetector.planFor(service), text)
                            } else {
                                key = text
                                step = ConnectStep.PickService
                            }
                        }
                    },
                    onManual = onManual,
                )

                ConnectStep.PickService -> PickServiceStep(
                    services = services,
                    onPick = { run(ProviderDetector.planFor(it), key) },
                    onOther = { step = ConnectStep.OtherServer },
                    onBack = { step = ConnectStep.Paste },
                )

                ConnectStep.OtherServer -> OtherServerStep(
                    address = address,
                    onAddress = { address = it },
                    onContinue = { runAddress(address, key) },
                    onBack = { step = ConnectStep.PickService },
                )

                is ConnectStep.Checking -> CheckingStep(
                    name = current.name,
                    onCancel = {
                        job?.cancel()
                        step = ConnectStep.Paste
                    },
                )

                is ConnectStep.Connected -> ConnectedStep(
                    step = current,
                    onAdd = { selected ->
                        val builtIn = current.plan.builtInId?.let { id ->
                            providers.firstOrNull { it.id == id } ?: DEFAULT_PROVIDERS.firstOrNull { it.id == id }
                        }
                        onSave(ProviderDetector.entryToSave(current.provider, builtIn, key, selected))
                    },
                )

                is ConnectStep.Failed -> FailedStep(
                    step = current,
                    onBack = { step = ConnectStep.Paste },
                    onManual = onManual,
                )
            }
        }
    }
}

@Composable
private fun StepTitle(title: String, body: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = title, style = MaterialTheme.typography.titleLarge)
        if (body != null) {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ColumnScope.PasteStep(
    input: String,
    onInput: (String) -> Unit,
    key: String,
    onKey: (String) -> Unit,
    onContinue: () -> Unit,
    onManual: () -> Unit,
) {
    val isAddress = ProviderDetector.looksLikeAddress(input)
    val detected = if (isAddress) null else ProviderDetector.serviceNameForKey(input)
    StepTitle(
        title = stringResource(R.string.connect_provider_title),
        body = stringResource(R.string.connect_provider_body),
    )
    // A pasted key is a secret, an address is not: mask the first field unless it reads as one.
    val looksLikeKey = !isAddress && !input.startsWith("http", ignoreCase = true) && input.length >= 16
    var inputVisible by remember { mutableStateOf(false) }
    AppTextField(
        value = input,
        onValueChange = onInput,
        visualTransformation = if (looksLikeKey && !inputVisible) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (looksLikeKey) {
            { KeyVisibilityToggle(visible = inputVisible, onToggle = { inputVisible = !inputVisible }) }
        } else {
            null
        },
        labelText = stringResource(R.string.connect_provider_input_label),
        supportingText = {
            Text(
                when {
                    detected != null -> stringResource(R.string.connect_provider_detected, detected)
                    isAddress -> stringResource(R.string.connect_provider_address_detected)
                    else -> stringResource(R.string.connect_provider_input_hint)
                }
            )
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (isAddress) {
        var keyVisible by remember { mutableStateOf(false) }
        AppTextField(
            value = key,
            onValueChange = onKey,
            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { KeyVisibilityToggle(visible = keyVisible, onToggle = { keyVisible = !keyVisible }) },
            labelText = stringResource(R.string.connect_provider_key_label),
            supportingText = { Text(stringResource(R.string.connect_provider_key_optional)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Spacer(modifier = Modifier.weight(1f))
    AppPrimaryButton(
        onClick = onContinue,
        enabled = input.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.connect_provider_continue))
    }
    AppQuietButton(onClick = onManual, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.connect_provider_manual))
    }
}

@Composable
private fun ColumnScope.PickServiceStep(
    services: List<KnownService>,
    onPick: (KnownService) -> Unit,
    onOther: () -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val shown = remember(services, query) {
        services.filter { it.name.contains(query.trim(), ignoreCase = true) }.sortedBy { it.name.lowercase() }
    }
    StepTitle(
        title = stringResource(R.string.connect_provider_which_service),
        body = stringResource(R.string.connect_provider_which_service_body),
    )
    AppTextField(
        value = query,
        onValueChange = { query = it },
        placeholder = { Text(stringResource(R.string.connect_provider_search_services)) },
        leadingIcon = { Icon(HugeIcons.Search01, null) },
        singleLine = true,
        shape = CircleShape,
        modifier = Modifier.fillMaxWidth(),
    )
    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
        items(shown, key = { it.name + it.baseUrl }) { service ->
            ChoiceRow(
                title = service.name,
                subtitle = ProviderDetector.hostOf(service.baseUrl).orEmpty(),
                onClick = { onPick(service) },
            )
        }
        item {
            ChoiceRow(
                title = stringResource(R.string.connect_provider_other_server),
                subtitle = stringResource(R.string.connect_provider_other_server_hint),
                onClick = onOther,
            )
        }
    }
    AppQuietButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.connect_provider_back))
    }
}

@Composable
private fun ChoiceRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AutoAIIcon(name = title, modifier = Modifier.size(32.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ColumnScope.OtherServerStep(
    address: String,
    onAddress: (String) -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
) {
    StepTitle(
        title = stringResource(R.string.connect_provider_other_server),
        body = stringResource(R.string.connect_provider_other_server_body),
    )
    AppTextField(
        value = address,
        onValueChange = onAddress,
        labelText = stringResource(R.string.connect_provider_address_label),
        supportingText = { Text(stringResource(R.string.connect_provider_address_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(modifier = Modifier.weight(1f))
    AppPrimaryButton(
        onClick = onContinue,
        enabled = ProviderDetector.looksLikeAddress(address),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.connect_provider_continue))
    }
    AppQuietButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.connect_provider_back))
    }
}

@Composable
private fun ColumnScope.CheckingStep(name: String, onCancel: () -> Unit) {
    Column(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        LoadingIndicator()
        Text(
            text = stringResource(R.string.connect_provider_checking, name),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
    AppQuietButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.cancel))
    }
}

@Composable
private fun ColumnScope.ConnectedStep(
    step: ConnectStep.Connected,
    onAdd: (List<Model>) -> Unit,
) {
    val chat = step.models.filter { it.type == ModelType.CHAT }
    var selected by remember(step) {
        mutableStateOf(if (chat.size <= PRESELECT_LIMIT) chat.map { it.modelId }.toSet() else emptySet())
    }
    var query by remember(step) { mutableStateOf("") }
    val shown = remember(step, query) {
        step.models.filter {
            it.modelId.contains(query.trim(), ignoreCase = true) ||
                it.displayName.contains(query.trim(), ignoreCase = true)
        }
    }
    val format = when (ProviderDetector.formatOf(step.provider)) {
        ApiFormat.ANTHROPIC -> "Anthropic"
        ApiFormat.GEMINI -> "Gemini"
        else -> "OpenAI"
    }
    StepTitle(
        title = stringResource(R.string.connect_provider_connected, step.plan.name),
        body = stringResource(R.string.connect_provider_format, format),
    )
    // A server that lists its models without a key does not show the key works; say so.
    if (!step.keyVerified) {
        Text(
            text = stringResource(R.string.connect_provider_key_unverified),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    step.modelsError?.let { reason ->
        Text(
            text = stringResource(R.string.connect_provider_models_error, reason),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (step.models.isEmpty()) {
        Text(
            text = stringResource(R.string.connect_provider_no_models),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    } else {
        Text(
            text = stringResource(R.string.connect_provider_models_found, step.models.size),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (step.models.size > 12) {
            AppTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.connect_provider_search_models)) },
                leadingIcon = { Icon(HugeIcons.Search01, null) },
                singleLine = true,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.connect_provider_selected_count, selected.size),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            AppQuietButton(onClick = { selected = selected + shown.map { it.modelId } }) {
                Text(stringResource(R.string.connect_provider_select_all))
            }
            AppQuietButton(onClick = { selected = selected - shown.map { it.modelId }.toSet() }) {
                Text(stringResource(R.string.connect_provider_select_none))
            }
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(shown, key = { it.modelId }) { model ->
                val checked = model.modelId in selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selected = if (checked) selected - model.modelId else selected + model.modelId },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = model.displayName.ifBlank { model.modelId },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (model.displayName.isNotBlank() && model.displayName != model.modelId) {
                            Text(
                                text = model.modelId,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
    AppPrimaryButton(
        onClick = { onAdd(step.models.filter { it.modelId in selected }) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.connect_provider_add, step.plan.name))
    }
}

@Composable
private fun ColumnScope.FailedStep(
    step: ConnectStep.Failed,
    onBack: () -> Unit,
    onManual: () -> Unit,
) {
    when (val result = step.result) {
        is ProviderProbe.Result.KeyRejected -> StepTitle(
            title = stringResource(R.string.connect_provider_key_rejected_title),
            body = stringResource(R.string.connect_provider_key_rejected_body, step.name),
        )

        is ProviderProbe.Result.Unreachable -> StepTitle(
            title = stringResource(R.string.connect_provider_unreachable_title),
            body = stringResource(R.string.connect_provider_unreachable_body, step.name, result.message),
        )

        else -> StepTitle(
            title = stringResource(R.string.connect_provider_nothing_title),
            body = stringResource(R.string.connect_provider_nothing_body),
        )
    }
    Spacer(modifier = Modifier.weight(1f))
    AppPrimaryButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.connect_provider_try_again))
    }
    AppQuietButton(onClick = onManual, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.connect_provider_manual))
    }
}

@Composable
private fun KeyVisibilityToggle(visible: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(
            if (visible) HugeIcons.ViewOff else HugeIcons.View,
            contentDescription = stringResource(
                if (visible) R.string.accessibility_hide_password else R.string.accessibility_show_password,
            ),
        )
    }
}
