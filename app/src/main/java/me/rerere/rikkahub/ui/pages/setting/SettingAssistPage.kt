package me.rerere.rikkahub.ui.pages.setting

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import org.koin.androidx.compose.koinViewModel

/**
 * A1 (SOTA round) - settings for the digital-assistant role. The status row re-reads the
 * system assistant setting on every resume, so it flips right after the user picks
 * RikkaHub in the system picker; the switches are the panel's capture defaults.
 */
@Composable
fun SettingAssistPage(vm: SettingVM = koinViewModel()) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()

    var isDefaultAssistant by remember { mutableStateOf(isDefaultAssistant(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isDefaultAssistant = isDefaultAssistant(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AppPage(title = stringResource(R.string.setting_page_assist)) { padding ->
        // The padding sits inside the scroll, so the content scrolls under the bars.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppCardGroup {
                item(
                    headlineContent = {
                        Text(
                            stringResource(
                                if (isDefaultAssistant) R.string.assist_settings_status_active
                                else R.string.assist_settings_status_inactive
                            )
                        )
                    },
                    supportingContent = {
                        if (!isDefaultAssistant) {
                            Text(stringResource(R.string.assist_settings_status_help))
                        }
                    },
                )
                item(
                    onClick = {
                        runCatching { context.startActivity(assistantSettingsIntent()) }
                            .onFailure {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                    },
                    headlineContent = { Text(stringResource(R.string.assist_settings_open)) },
                )
            }

            AppCardGroup(title = stringResource(R.string.assist_settings_options)) {
                row(
                    title = R.string.assist_settings_include_text,
                    subtitle = R.string.assist_settings_include_text_desc,
                    checked = settings.assistIncludeScreenText,
                    onCheckedChange = { vm.updateSettings { latest -> latest.copy(assistIncludeScreenText = it) } },
                )
                row(
                    title = R.string.assist_settings_include_screenshot,
                    subtitle = R.string.assist_settings_include_screenshot_desc,
                    checked = settings.assistIncludeScreenshot,
                    onCheckedChange = { vm.updateSettings { latest -> latest.copy(assistIncludeScreenshot = it) } },
                )
                row(
                    title = R.string.assist_settings_voice_reply,
                    subtitle = R.string.assist_settings_voice_reply_desc,
                    checked = settings.assistVoiceReply,
                    onCheckedChange = { vm.updateSettings { latest -> latest.copy(assistVoiceReply = it) } },
                )
            }

            AppCardGroup(title = stringResource(R.string.assist_settings_howto)) {
                item(
                    headlineContent = { Text(stringResource(R.string.assist_settings_howto_gesture)) },
                    supportingContent = { Text(stringResource(R.string.assist_settings_howto_body)) },
                )
            }
        }
    }
}

/** true when the system's assistant setting points at this package. */
private fun isDefaultAssistant(context: Context): Boolean {
    val value = runCatching {
        Settings.Secure.getString(context.contentResolver, "assistant")
    }.getOrNull().orEmpty()
    return value.contains(context.packageName)
}

/** The system assistant picker; callers fall back to plain settings if the OEM lacks it. */
private fun assistantSettingsIntent(): Intent =
    Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
