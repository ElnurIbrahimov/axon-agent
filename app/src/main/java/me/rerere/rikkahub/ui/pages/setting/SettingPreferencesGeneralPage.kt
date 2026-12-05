package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import kotlin.math.roundToInt

@Composable
fun SettingPreferencesGeneralPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var ttsPlaybackSpeed by remember(settings.defaultTTSPlaybackSpeed) {
        mutableFloatStateOf(settings.defaultTTSPlaybackSpeed)
    }

    fun updateDisplaySetting(setting: DisplaySetting) {
        displaySetting = setting
        vm.updateSettings { latest -> latest.copy(displaySetting = setting) }
    }

    AppPage(title = stringResource(R.string.setting_row_behaviour)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                var createNewConversationOnStart by rememberSharedPreferenceBoolean(
                    "create_new_conversation_on_start",
                    true
                )
                AppCardGroup {
                    row(
                        title = R.string.setting_display_page_create_new_conversation_on_start_title,
                        subtitle = R.string.setting_display_page_create_new_conversation_on_start_desc,
                        checked = createNewConversationOnStart,
                        onCheckedChange = { createNewConversationOnStart = it },
                    )
                    row(
                        title = R.string.setting_display_page_cache_friendly_placeholders_title,
                        subtitle = R.string.setting_display_page_cache_friendly_placeholders_desc,
                        checked = displaySetting.cacheFriendlyPlaceholders,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(cacheFriendlyPlaceholders = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_send_on_enter_title,
                        subtitle = R.string.setting_display_page_send_on_enter_desc,
                        checked = displaySetting.sendOnEnter,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(sendOnEnter = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_show_message_jumper_title,
                        subtitle = R.string.setting_display_page_show_message_jumper_desc,
                        checked = displaySetting.showMessageJumper,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(showMessageJumper = it)) },
                    )
                    if (displaySetting.showMessageJumper) {
                        row(
                            title = R.string.setting_display_page_message_jumper_position_title,
                            subtitle = R.string.setting_display_page_message_jumper_position_desc,
                            checked = displaySetting.messageJumperOnLeft,
                            onCheckedChange = { updateDisplaySetting(displaySetting.copy(messageJumperOnLeft = it)) },
                        )
                    }
                    row(
                        title = R.string.setting_task_check_title,
                        subtitle = R.string.setting_task_check_desc,
                        checked = displaySetting.checkTaskAnswers,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(checkTaskAnswers = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_enable_auto_scroll_title,
                        subtitle = R.string.setting_display_page_enable_auto_scroll_desc,
                        checked = displaySetting.enableAutoScroll,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableAutoScroll = it)) },
                    )
                    row(
                        title = R.string.setting_pin_question_title,
                        subtitle = R.string.setting_pin_question_desc,
                        checked = displaySetting.pinQuestionOnSend,
                        enabled = displaySetting.enableAutoScroll,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(pinQuestionOnSend = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_use_app_icon_style_loading_indicator_title,
                        subtitle = R.string.setting_display_page_use_app_icon_style_loading_indicator_desc,
                        checked = displaySetting.useAppIconStyleLoadingIndicator,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(useAppIconStyleLoadingIndicator = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_enable_blur_effect_title,
                        subtitle = R.string.setting_display_page_enable_blur_effect_desc,
                        checked = displaySetting.enableBlurEffect,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableBlurEffect = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_enable_message_generation_haptic_effect_title,
                        subtitle = R.string.setting_display_page_enable_message_generation_haptic_effect_desc,
                        checked = displaySetting.enableMessageGenerationHapticEffect,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableMessageGenerationHapticEffect = it)) },
                    )
                    // Privacy toggles live with the display switches.
                    row(
                        title = R.string.setting_general_secure_window_title,
                        subtitle = R.string.setting_general_secure_window_desc,
                        checked = displaySetting.secureWindow,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(secureWindow = it)) },
                    )
                    row(
                        title = R.string.setting_general_lock_screen_notifications_title,
                        subtitle = R.string.setting_general_lock_screen_notifications_desc,
                        checked = displaySetting.hideNotificationContentOnLockScreen,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(hideNotificationContentOnLockScreen = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_skip_crop_image_title,
                        subtitle = R.string.setting_display_page_skip_crop_image_desc,
                        checked = displaySetting.skipCropImage,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(skipCropImage = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_paste_long_text_as_file_title,
                        subtitle = R.string.setting_display_page_paste_long_text_as_file_desc,
                        checked = displaySetting.pasteLongTextAsFile,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(pasteLongTextAsFile = it)) },
                    )
                    if (displaySetting.pasteLongTextAsFile) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_paste_long_text_threshold_title)) },
                            supportingContent = {
                                var thresholdText by remember(displaySetting.pasteLongTextThreshold) {
                                    mutableStateOf(displaySetting.pasteLongTextThreshold.toString())
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TextField(
                                        value = thresholdText,
                                        onValueChange = { value ->
                                            thresholdText = value.filter { it.isDigit() }
                                            parsePasteLongTextThreshold(thresholdText)?.let { threshold ->
                                                updateDisplaySetting(displaySetting.copy(pasteLongTextThreshold = threshold))
                                            }
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        singleLine = true,
                                        isError = parsePasteLongTextThreshold(thresholdText) == null,
                                        modifier = Modifier.width(100.dp),
                                    )
                                }
                            },
                        )
                    }
                    row(
                        title = R.string.setting_display_page_volume_key_scroll_title,
                        subtitle = R.string.setting_display_page_volume_key_scroll_desc,
                        checked = displaySetting.enableVolumeKeyScroll,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(enableVolumeKeyScroll = it)) },
                    )
                    if (displaySetting.enableVolumeKeyScroll) {
                        item(
                            headlineContent = { Text(stringResource(R.string.setting_display_page_volume_key_scroll_ratio)) },
                            supportingContent = {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = displaySetting.volumeKeyScrollRatio,
                                        onValueChange = {
                                            updateDisplaySetting(displaySetting.copy(volumeKeyScrollRatio = it))
                                        },
                                        valueRange = 0.25f..1.0f,
                                        steps = 2,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(text = "${(displaySetting.volumeKeyScrollRatio * 100).toInt()}%")
                                }
                            }
                        )
                    }
                }
            }

            item {
                // How long one answer may run and how many tool steps it may take - limits on every
                // chat, so they live here rather than in Settings -> Termux (still stored there).
                val termuxVm: me.rerere.rikkahub.ui.pages.setting.termux.SettingTermuxViewModel = koinViewModel()
                val limits by termuxVm.config.collectAsStateWithLifecycle()
                AppCardGroup(title = stringResource(R.string.setting_agent_limits_title)) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_termux_turn_budget)) },
                        supportingContent = { Text(stringResource(R.string.setting_termux_turn_budget_desc)) },
                        trailingContent = {
                            me.rerere.rikkahub.ui.pages.setting.termux.TimeoutInput(
                                currentValue = limits.turnBudgetMs / 60_000L,
                                unitLabel = stringResource(R.string.setting_termux_unit_minutes),
                                onCommit = termuxVm::setTurnBudgetMinutes,
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_termux_max_tool_steps)) },
                        supportingContent = { Text(stringResource(R.string.setting_termux_max_tool_steps_desc)) },
                        trailingContent = {
                            me.rerere.rikkahub.ui.pages.setting.termux.TimeoutInput(
                                currentValue = limits.maxToolSteps.toLong(),
                                unitLabel = stringResource(R.string.setting_termux_unit_steps),
                                onCommit = termuxVm::setMaxToolSteps,
                            )
                        },
                    )
                }
            }

            item {
                AppCardGroup(title = stringResource(R.string.setting_page_tts_settings)) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_tts_page_default_playback_speed))
                        },
                        supportingContent = {
                            Column {
                                Text(stringResource(R.string.setting_tts_page_default_playback_speed_description))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = ttsPlaybackSpeed,
                                        onValueChange = {
                                            ttsPlaybackSpeed = (it * 10).roundToInt() / 10f
                                        },
                                        onValueChangeFinished = {
                                            vm.updateSettings { latest -> latest.copy(defaultTTSPlaybackSpeed = ttsPlaybackSpeed) }
                                        },
                                        valueRange = 0.5f..2.0f,
                                        steps = 14,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(text = "x${"%.1f".format(ttsPlaybackSpeed)}")
                                }
                            }
                        },
                    )
                    row(
                        title = R.string.setting_display_page_tts_only_read_quoted_title,
                        subtitle = R.string.setting_display_page_tts_only_read_quoted_desc,
                        checked = displaySetting.ttsOnlyReadQuoted,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(ttsOnlyReadQuoted = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_tts_read_outside_brackets_title,
                        subtitle = R.string.setting_display_page_tts_read_outside_brackets_desc,
                        checked = displaySetting.ttsOnlyReadOutsideBrackets,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(ttsOnlyReadOutsideBrackets = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_auto_play_tts_title,
                        subtitle = R.string.setting_display_page_auto_play_tts_desc,
                        checked = displaySetting.autoPlayTTSAfterGeneration,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(autoPlayTTSAfterGeneration = it)) },
                    )
                    row(
                        title = R.string.setting_display_page_stream_tts_title,
                        subtitle = R.string.setting_display_page_stream_tts_desc,
                        checked = displaySetting.streamTtsWhileGenerating,
                        onCheckedChange = { updateDisplaySetting(displaySetting.copy(streamTtsWhileGenerating = it)) },
                    )
                }
            }
        }
    }
}

/**
 * Parses the paste-long-text-as-file threshold field. Returns null for text that is not a
 * valid integer within the persisted 100..10000 range, so the caller can keep showing what
 * the user typed without writing an invalid value to the store.
 */
internal fun parsePasteLongTextThreshold(text: String): Int? {
    val value = text.toIntOrNull() ?: return null
    return value.takeIf { it in 100..10000 }
}
