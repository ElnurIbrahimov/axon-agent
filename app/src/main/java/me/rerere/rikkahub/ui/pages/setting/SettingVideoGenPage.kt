package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.videogen.VideoGenConfig
import me.rerere.rikkahub.videogen.VideoGenPreferences
import me.rerere.rikkahub.videogen.VideoGenProvider
import org.koin.compose.koinInject

/**
 * Settings for the generate_video tool: pick one of the :videogen providers, store its
 * API key + model. Keys live in the `video_gen` DataStore, which is credential-gated in
 * backups. Videos themselves land in filesDir/videos via the poll worker.
 */
@Composable
fun SettingVideoGenPage() {
    val prefs: VideoGenPreferences = koinInject()
    // Collect with a null initial value: seeding the text fields from the
    // empty DEFAULT config raced the first real emission (the provider key matched, so
    // `remember(cfg.provider)` never re-seeded) and a stored key/model looked lost - then
    // the per-keystroke save overwrote the stored value from the blank field.
    val loaded by androidx.compose.runtime.remember(prefs) { prefs.configFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val cfg = loaded ?: VideoGenConfig()
    val scope = rememberCoroutineScope()

    var apiKeyText by remember { mutableStateOf("") }
    var modelText by remember { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }
    var seededProvider by remember { mutableStateOf<VideoGenProvider?>(null) }
    LaunchedEffect(loaded) {
        val real = loaded ?: return@LaunchedEffect
        videoGenSeedFor(seededProvider, real)?.let { seed ->
            seededProvider = real.provider
            apiKeyText = seed.first
            modelText = seed.second
        }
    }

    AppPage(title = stringResource(R.string.setting_page_video_gen)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AppCardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = stringResource(R.string.setting_page_video_gen_provider),
                ) {
                    // Rows instead of a segmented control: the provider names are too long
                    // for three segments on a phone (the last one used to wrap mid-word and
                    // overflow the pill).
                    VideoGenProvider.entries.forEach { provider ->
                        item(
                            onClick = { scope.launch { prefs.setProvider(provider) } },
                            headlineContent = { Text(provider.displayName) },
                            trailingContent = {
                                RadioButton(
                                    selected = cfg.provider == provider,
                                    onClick = { scope.launch { prefs.setProvider(provider) } },
                                )
                            },
                        )
                    }
                }
            }

            item {
                AppCardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = stringResource(R.string.setting_page_video_gen_credentials),
                ) {
                    item(
                        headlineContent = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                AppTextField(
                                    value = apiKeyText,
                                    onValueChange = { value ->
                                        apiKeyText = value.trim()
                                        scope.launch { prefs.setApiKey(cfg.provider, apiKeyText) }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    labelText = stringResource(R.string.video_gen_page_api_key),
                                    supportingText = { Text(stringResource(R.string.video_gen_page_api_key_desc)) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    visualTransformation = if (keyVisible) VisualTransformation.None
                                        else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { keyVisible = !keyVisible }) {
                                            Icon(
                                                imageVector = if (keyVisible) HugeIcons.ViewOff else HugeIcons.View,
                                                contentDescription = stringResource(R.string.accessibility_toggle_key_visibility),
                                            )
                                        }
                                    },
                                    singleLine = true,
                                )
                            }
                        },
                    )
                    item(
                        headlineContent = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                AppTextField(
                                    value = modelText,
                                    onValueChange = { value ->
                                        modelText = value.trim()
                                        scope.launch { prefs.setModel(cfg.provider, modelText) }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    labelText = stringResource(R.string.video_gen_page_model),
                                    supportingText = {
                                        Text(stringResource(R.string.video_gen_page_model_desc, cfg.provider.defaultModel))
                                    },
                                    placeholder = { Text(cfg.provider.defaultModel) },
                                    singleLine = true,
                                )
                            }
                        },
                    )
                    // A key from MiniMax's or Alibaba Cloud's international site needs its own host: a
                    // choice of the two the vendor documents, never free text his key could be sent to.
                    val international = cfg.provider.internationalBaseUrl
                    val mainland = cfg.provider.mainlandBaseUrl
                    if (international != null && mainland != null) {
                        val picked = cfg.isInternational(cfg.provider)
                        item(
                            headlineContent = { Text(stringResource(R.string.video_gen_page_base_url)) },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(stringResource(R.string.video_gen_page_base_url_desc, international, mainland))
                                    androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        me.rerere.rikkahub.ui.components.ui.AppFilterChip(
                                            selected = !picked,
                                            onClick = { scope.launch { prefs.setBaseUrl(cfg.provider, "") } },
                                            label = { Text(stringResource(R.string.video_gen_page_region_mainland)) },
                                        )
                                        me.rerere.rikkahub.ui.components.ui.AppFilterChip(
                                            selected = picked,
                                            onClick = { scope.launch { prefs.setBaseUrl(cfg.provider, international) } },
                                            label = { Text(stringResource(R.string.video_gen_page_region_international)) },
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }

            item {
                MediaDailyCaps(prefs)
            }

            item {
                AppCardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(
                        headlineContent = { Text(stringResource(R.string.video_gen_page_note)) },
                    )
                }
            }
        }
    }
}

/**
 * Seeding decision for the VideoGen text fields: null whenever the current
 * provider already seeded (an edit must never be clobbered by a re-emission), otherwise
 * the stored key/model for the loaded provider. Pure so the re-seed rules are unit-testable.
 */
internal fun videoGenSeedFor(
    seededProvider: VideoGenProvider?,
    loaded: VideoGenConfig,
): Pair<String, String>? =
    if (seededProvider == loaded.provider) {
        null
    } else {
        loaded.apiKeyFor(loaded.provider) to loaded.models[loaded.provider].orEmpty()
    }

/**
 * X10: how many paid images, videos and songs the assistant may make a day, with today's count
 * beside each. Counts only, no prices (they go stale). Empty = no limit.
 */
@Composable
private fun MediaDailyCaps(prefs: VideoGenPreferences) {
    val ledger: me.rerere.rikkahub.data.ai.media.MediaLedger = koinInject()
    val scope = rememberCoroutineScope()
    val caps by remember(prefs) { prefs.dailyCapsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    var today by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(ledger) {
        today = me.rerere.rikkahub.data.ai.media.MediaLedger.KINDS.associateWith { ledger.todayCount(it) }
    }
    val texts = remember { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(caps) {
        val loaded = caps ?: return@LaunchedEffect
        if (texts.value == null) texts.value = me.rerere.rikkahub.data.ai.media.MediaLedger.KINDS.associateWith { loaded[it]?.toString().orEmpty() }
    }
    AppCardGroup(
        modifier = Modifier.fillMaxWidth(),
        title = stringResource(R.string.video_gen_page_caps),
    ) {
        item(headlineContent = { Text(stringResource(R.string.video_gen_page_caps_desc)) })
        me.rerere.rikkahub.data.ai.media.MediaLedger.KINDS.forEach { kind ->
            item(
                headlineContent = {
                    AppTextField(
                        value = texts.value?.get(kind).orEmpty(),
                        onValueChange = { value ->
                            val digits = value.filter { it.isDigit() }.take(4)
                            texts.value = texts.value.orEmpty() + (kind to digits)
                            scope.launch { prefs.setDailyCap(kind, digits.toIntOrNull()) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        labelText = stringResource(
                            when (kind) {
                                "image" -> R.string.video_gen_page_cap_images
                                "video" -> R.string.video_gen_page_cap_videos
                                else -> R.string.video_gen_page_cap_music
                            },
                            today[kind] ?: 0,
                        ),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                },
            )
        }
    }
}
