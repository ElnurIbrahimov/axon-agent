package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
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
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.videogen.IMAGE_MEDIA
import me.rerere.rikkahub.videogen.MediaGenConfig
import me.rerere.rikkahub.videogen.MediaKind
import me.rerere.rikkahub.videogen.MediaService
import me.rerere.rikkahub.videogen.MUSIC_MEDIA
import me.rerere.rikkahub.videogen.VideoGenPreferences
import org.koin.compose.koinInject

/** Settings -> Image generation: every image service listed, the chosen one's key and model below. */
@Composable
fun SettingImageGenPage() {
    MediaServicePage(
        title = R.string.setting_page_image_gen,
        kind = IMAGE_MEDIA,
        noneLabel = R.string.media_service_none_image,
        noneDescription = R.string.media_service_none_image_desc,
        note = R.string.media_service_image_note,
    )
}

/** Settings -> Music generation: the music services for generate_music. */
@Composable
fun SettingMusicGenPage() {
    MediaServicePage(
        title = R.string.setting_page_music_gen,
        kind = MUSIC_MEDIA,
        noneLabel = R.string.media_service_none_music,
        noneDescription = R.string.media_service_none_music_desc,
        note = R.string.media_service_music_note,
    )
}

/**
 * One page for a media kind (image, music): a row per service with a radio and whether its key
 * is saved, then the chosen service's key and model. Keys live in the encrypted video_gen store,
 * which backups only carry when credentials are included.
 */
@Composable
internal fun <P : MediaService> MediaServicePage(
    @StringRes title: Int,
    kind: MediaKind<P>,
    @StringRes noneLabel: Int,
    @StringRes noneDescription: Int,
    @StringRes note: Int,
) {
    val prefs: VideoGenPreferences = koinInject()
    val loaded by androidx.compose.runtime.remember(prefs, kind) { prefs.mediaConfigFlow(kind) }.collectAsStateWithLifecycle(initialValue = null)
    val config = loaded ?: MediaGenConfig()
    val scope = rememberCoroutineScope()

    var apiKeyText by remember { mutableStateOf("") }
    var modelText by remember { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }
    var seeded by remember { mutableStateOf<P?>(null) }
    // Seed the fields once per chosen service, never on a re-emission of the same one: the
    // per-keystroke save would otherwise race a stale value back into the field.
    LaunchedEffect(loaded?.provider) {
        val real = loaded ?: return@LaunchedEffect
        val chosen = real.provider ?: return@LaunchedEffect
        if (seeded != chosen) {
            seeded = chosen
            apiKeyText = real.apiKeyFor(chosen)
            modelText = real.models[chosen].orEmpty()
        }
    }

    AppPage(title = stringResource(title)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AppCardGroup(modifier = Modifier.fillMaxWidth(), title = stringResource(R.string.media_service_title)) {
                    item(
                        onClick = { scope.launch { prefs.setMediaProvider(kind, null) } },
                        headlineContent = { Text(stringResource(noneLabel)) },
                        supportingContent = { Text(stringResource(noneDescription)) },
                        trailingContent = {
                            RadioButton(
                                selected = config.provider == null,
                                onClick = { scope.launch { prefs.setMediaProvider(kind, null) } },
                            )
                        },
                    )
                    kind.entries.forEach { service ->
                        val hasKey = config.apiKeyFor(service).isNotBlank()
                        item(
                            onClick = { scope.launch { prefs.setMediaProvider(kind, service) } },
                            headlineContent = { Text(service.displayName) },
                            supportingContent = {
                                Tag(type = if (hasKey) TagType.SUCCESS else TagType.DEFAULT) {
                                    Text(stringResource(if (hasKey) R.string.media_service_key_set else R.string.media_service_no_key))
                                }
                            },
                            trailingContent = {
                                RadioButton(
                                    selected = config.provider == service,
                                    onClick = { scope.launch { prefs.setMediaProvider(kind, service) } },
                                )
                            },
                        )
                    }
                }
            }

            val chosen = config.provider
            if (chosen != null) {
                item {
                    AppCardGroup(
                        modifier = Modifier.fillMaxWidth(),
                        title = stringResource(R.string.media_service_credentials, chosen.displayName),
                    ) {
                        item(
                            headlineContent = {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    AppTextField(
                                        value = apiKeyText,
                                        onValueChange = { value ->
                                            apiKeyText = value.trim()
                                            scope.launch { prefs.setMediaApiKey(kind, chosen, apiKeyText) }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        labelText = stringResource(R.string.media_service_key),
                                        supportingText = { Text(stringResource(R.string.media_service_key_hint, chosen.keyHint)) },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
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
                                            scope.launch { prefs.setMediaModel(kind, chosen, modelText) }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        labelText = stringResource(R.string.media_service_model),
                                        supportingText = { Text(stringResource(R.string.media_service_model_hint, chosen.defaultModel)) },
                                        placeholder = { Text(chosen.defaultModel) },
                                        singleLine = true,
                                    )
                                }
                            },
                        )
                    }
                }
            }

            item {
                AppCardGroup(modifier = Modifier.fillMaxWidth()) {
                    item(headlineContent = { Text(stringResource(note)) })
                }
            }
        }
    }
}
