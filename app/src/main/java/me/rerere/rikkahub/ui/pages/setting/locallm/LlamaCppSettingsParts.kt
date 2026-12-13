package me.rerere.rikkahub.ui.pages.setting.locallm

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.llamacpp.ContextPlanner
import me.rerere.llamacpp.LlamaCppLoadFacts
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.MemoryGuard
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.local.LocalPromptBudget
import me.rerere.rikkahub.data.ai.local.PromptSpeed
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.pages.setting.storage.formatStorageBytes
import me.rerere.rikkahub.ui.theme.appSurfaces
import java.text.NumberFormat

/** The speed kept for [modelId] on the processor and threads its load uses ([facts]); null when
 *  none was learnt there yet. */
internal fun llamaCppSpeedOf(
    samples: Map<String, LocalRuntimePreferences.SpeedSample>,
    modelId: String,
    facts: LlamaCppLoadFacts?,
): LocalRuntimePreferences.SpeedSample? =
    facts?.let { samples[LocalRuntimePreferences.speedKey(modelId, it.accelerator, it.threads)] }

/** Milliseconds to the first word of a follow-up and of a new chat on a model of [contextTokens]
 *  that reads at [speed] ([LocalPromptBudget]'s estimates); null without both. */
internal fun llamaCppFirstWordMs(contextTokens: Int?, speed: LocalRuntimePreferences.SpeedSample?): Pair<Long, Long>? {
    if (contextTokens == null || speed == null) return null
    val budget = LocalPromptBudget.of(
        contextTokens = contextTokens,
        sample = PromptSpeed(speed.prefillTokensPerSecond, speed.fixedCostMs),
        onGpu = false,
        inputTokens = ContextPlanner.inputTokenBudget(contextTokens),
    )
    if (!budget.measured) return null
    return budget.followUpFirstWordMs to budget.newChatFirstWordMs
}

/** What to tell the owner before a download of [fileBytes] (with the catalog's [minMemGb], null for
 *  none), from this phone's memory now, with [reclaimableBytes] a loaded model would give back
 *  ([MemoryGuard.installWarning]). */
internal fun installWarningNow(context: Context, fileBytes: Long, minMemGb: Int?, reclaimableBytes: Long = 0L): MemoryGuard.InstallWarning? =
    MemoryGuard.installWarning(
        fileBytes = fileBytes,
        minMemGb = minMemGb,
        deviceGb = MemoryGuard.deviceTotalMemoryGb(context),
        availMemBytes = MemoryGuard.availableMemoryBytes(context),
        reclaimableBytes = reclaimableBytes,
    )

private fun tokens(count: Int): String = NumberFormat.getIntegerInstance().format(count)

@Composable
private fun seconds(ms: Long): String {
    val whole = ((ms + 500) / 1_000).toInt()
    return pluralStringResource(R.plurals.local_llm_llamacpp_seconds, whole, whole)
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * What an installed llama.cpp model runs with here: the processor and threads, its context and
 * any ceiling on it, what its load holds in memory against the phone's, its speeds and the first
 * word they predict, and its speed test. "Not measured yet" wherever nothing is known.
 */
@Composable
internal fun LlamaCppModelDetails(
    facts: LlamaCppLoadFacts?,
    speed: LocalRuntimePreferences.SpeedSample?,
    cap: LocalRuntimePreferences.ContextCap?,
    deviceMemoryBytes: Long,
    speedTest: SettingLocalLlmViewModel.SpeedTestState?,
    otherTestRunning: Boolean,
    onTestSpeed: () -> Unit,
    onCancelSpeedTest: () -> Unit,
) {
    val notMeasured = stringResource(R.string.local_llm_llamacpp_not_measured)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(top = 4.dp)) {
        DetailLine(
            stringResource(R.string.local_llm_llamacpp_processor_label),
            when {
                facts == null -> notMeasured
                facts.onFastCores -> pluralStringResource(R.plurals.local_llm_llamacpp_processor_fast, facts.threads, facts.threads)
                else -> pluralStringResource(R.plurals.local_llm_llamacpp_processor_all, facts.threads, facts.threads)
            },
        )
        val context = facts?.contextTokens
        DetailLine(
            stringResource(R.string.local_llm_llamacpp_context_label),
            when {
                context == null -> notMeasured
                facts.loaded -> pluralStringResource(R.plurals.local_llm_llamacpp_context_loaded, context, tokens(context))
                else -> pluralStringResource(R.plurals.local_llm_llamacpp_context_planned, context, tokens(context))
            },
        )
        cap?.let {
            DetailLine(stringResource(R.string.local_llm_llamacpp_ceiling_label), ceilingText(it))
        }
        DetailLine(
            stringResource(R.string.local_llm_llamacpp_memory_label),
            facts?.residentBytes?.let { stringResource(R.string.local_llm_llamacpp_memory_value, formatStorageBytes(it), formatStorageBytes(deviceMemoryBytes)) }
                ?: notMeasured,
        )
        DetailLine(
            stringResource(R.string.local_llm_llamacpp_speed_label),
            speed?.let { stringResource(R.string.local_llm_llamacpp_speed_value, it.prefillTokensPerSecond, it.decodeTokensPerSecond) }
                ?: notMeasured,
        )
        DetailLine(
            stringResource(R.string.local_llm_llamacpp_first_word_label),
            llamaCppFirstWordMs(context, speed)?.let { (followUp, newChat) ->
                stringResource(R.string.local_llm_llamacpp_first_word_value, seconds(followUp), seconds(newChat))
            } ?: notMeasured,
        )

        when (speedTest) {
            is SettingLocalLlmViewModel.SpeedTestState.Running -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.local_llm_llamacpp_speed_test_running),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f),
                    )
                    AppQuietButton(onClick = onCancelSpeedTest) { Text(stringResource(R.string.cancel)) }
                }
            }
            else -> {
                when (speedTest) {
                    is SettingLocalLlmViewModel.SpeedTestState.Done -> Text(
                        stringResource(
                            R.string.local_llm_llamacpp_speed_test_done,
                            speedTest.result.promptTokensPerSecond,
                            speedTest.result.replyTokensPerSecond,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    is SettingLocalLlmViewModel.SpeedTestState.Busy -> Text(
                        stringResource(R.string.local_llm_llamacpp_speed_test_busy),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    is SettingLocalLlmViewModel.SpeedTestState.Failed -> Text(
                        stringResource(R.string.local_llm_llamacpp_speed_test_failed, speedTest.message),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
                AppSecondaryButton(onClick = onTestSpeed, enabled = !otherTestRunning) {
                    Text(stringResource(R.string.local_llm_llamacpp_speed_test))
                }
                Text(
                    stringResource(R.string.local_llm_llamacpp_speed_test_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The ceiling on a model's context and why it was set. */
@Composable
private fun ceilingText(cap: LocalRuntimePreferences.ContextCap): String {
    val id = when (cap.cause) {
        LocalRuntimePreferences.ContextCap.Cause.MEMORY -> R.plurals.local_llm_llamacpp_ceiling_memory
        LocalRuntimePreferences.ContextCap.Cause.CRASH -> R.plurals.local_llm_llamacpp_ceiling_crash
        null -> R.plurals.local_llm_llamacpp_ceiling_unknown
    }
    return pluralStringResource(id, cap.maxContext, tokens(cap.maxContext))
}

/**
 * The banner for a model whose context the load guard capped: what happened while it loaded, the
 * size it loads at now, and a way back to the full ladder. One stopped at its smallest size is not
 * loaded at all while the cap holds ([LocalRuntimePreferences.ContextCap.refusesLoad]): the banner
 * says so, and "Load anyway" lifts the cap.
 */
@Composable
internal fun LlamaCppCapBanner(fileName: String, cap: LocalRuntimePreferences.ContextCap, onClear: () -> Unit) {
    val id = when (cap.cause) {
        LocalRuntimePreferences.ContextCap.Cause.MEMORY -> R.plurals.local_llm_llamacpp_cap_banner_memory
        LocalRuntimePreferences.ContextCap.Cause.CRASH -> R.plurals.local_llm_llamacpp_cap_banner_crash
        null -> R.plurals.local_llm_llamacpp_cap_banner_unknown
    }
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentPadding = PaddingValues(12.dp),
    ) {
        Text(
            text = if (cap.refusesLoad) {
                val refused = if (cap.cause == LocalRuntimePreferences.ContextCap.Cause.CRASH) {
                    R.plurals.local_llm_llamacpp_cap_banner_refused_crash
                } else {
                    R.plurals.local_llm_llamacpp_cap_banner_refused_memory
                }
                pluralStringResource(refused, cap.failedContext, fileName, tokens(cap.failedContext))
            } else {
                pluralStringResource(id, cap.maxContext, fileName, tokens(cap.failedContext), tokens(cap.maxContext))
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
        AppQuietButton(onClick = onClear) {
            Text(stringResource(if (cap.refusesLoad) R.string.local_llm_memory_confirm_load_anyway else R.string.local_llm_llamacpp_cap_clear))
        }
    }
}

@Composable
private fun SwitchRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/**
 * llama.cpp's safety switches: the threads on the fast cores ([fastCores], the ones found here),
 * and prompt checkpoints, each applied at the next load, which a loaded model makes at its next
 * message; and saved prompt starts, from the next message.
 */
@Composable
internal fun LlamaCppAdvancedSection(
    pinThreads: Boolean,
    checkpoints: Boolean,
    fastCores: List<Int>,
    onPinThreads: (Boolean) -> Unit,
    onCheckpoints: (Boolean) -> Unit,
    savedStarts: Boolean,
    onSavedStarts: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
        Text(stringResource(R.string.local_llm_llamacpp_advanced_title), style = MaterialTheme.typography.titleSmall)
        SwitchRow(
            title = stringResource(R.string.local_llm_llamacpp_pin_title),
            description = stringResource(R.string.local_llm_llamacpp_pin_desc),
            checked = pinThreads,
            onChange = onPinThreads,
        )
        Text(
            text = if (fastCores.isEmpty()) {
                stringResource(R.string.local_llm_llamacpp_fast_cores_none)
            } else {
                pluralStringResource(R.plurals.local_llm_llamacpp_fast_cores_found, fastCores.size, fastCores.joinToString(", "))
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SwitchRow(
            title = stringResource(R.string.local_llm_llamacpp_checkpoints_title),
            description = stringResource(R.string.local_llm_llamacpp_checkpoints_desc),
            checked = checkpoints,
            onChange = onCheckpoints,
        )
        SwitchRow(
            title = stringResource(R.string.local_llm_llamacpp_starts_title),
            description = stringResource(R.string.local_llm_llamacpp_starts_desc),
            checked = savedStarts,
            onChange = onSavedStarts,
        )
    }
}

/** Asks before a download [warning] says may not suit this phone; "Install anyway" goes on. */
@Composable
internal fun InstallWarningDialog(
    warning: MemoryGuard.InstallWarning,
    onInstallAnyway: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.local_llm_memory_confirm_title)) },
        text = {
            Text(
                when (warning) {
                    is MemoryGuard.InstallWarning.BelowMinimum ->
                        stringResource(R.string.local_llm_memory_confirm_body, warning.minGb, warning.deviceGb)
                    is MemoryGuard.InstallWarning.TooLargeNow -> stringResource(
                        R.string.local_llm_insufficient_memory_format,
                        warning.tooLarge.requiredFreeBytes / 1_000_000,
                        warning.tooLarge.modelFileBytes / 1_000_000,
                        warning.tooLarge.availMemBytes / 1_000_000,
                    )
                }
            )
        },
        confirmButton = {
            AppPrimaryButton(onClick = onInstallAnyway) {
                Text(stringResource(R.string.local_llm_install_anyway))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
