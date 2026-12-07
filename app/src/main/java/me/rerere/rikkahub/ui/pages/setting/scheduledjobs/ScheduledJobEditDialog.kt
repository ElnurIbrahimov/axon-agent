package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * The job screen's editor for a repeating job at a clock time: the time, the weekdays and, for a
 * model job, its prompt. Save sends only what changed ([jobEditFields]); anything else about the
 * job is changed in a chat ([onEditInChat]). [refusal] is why the last save was not stored.
 */
@Composable
internal fun ScheduledJobEditDialog(
    form: JobEditForm,
    refusal: String?,
    onSave: (JsonObject) -> Unit,
    onEditInChat: () -> Unit,
    onDismiss: () -> Unit,
) {
    var hour by remember { mutableIntStateOf(form.hour) }
    var minute by remember { mutableIntStateOf(form.minute) }
    var days by remember { mutableStateOf(form.days) }
    var prompt by remember { mutableStateOf(form.prompt.orEmpty()) }
    var showTimePicker by remember { mutableStateOf(false) }
    // NonObservableLocale: weekday names and the first day of the week follow the composition.
    val locale = LocalConfiguration.current.locales[0]
    val week = remember(locale) {
        val first = WeekFields.of(locale).firstDayOfWeek
        (0L until 7L).map { first.plus(it) }
    }
    val fields = jobEditFields(form, JobEditForm(hour, minute, days, form.prompt?.let { prompt }))
    val promptMissing = form.prompt != null && prompt.isBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.jobs_page_edit_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.jobs_page_edit_time))
                    AppQuietButton(onClick = { showTimePicker = true }, accent = true) {
                        Text(jobClockLabel(hour, minute))
                    }
                }
                Text(stringResource(R.string.jobs_page_edit_days))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    week.forEach { day ->
                        AppFilterChip(
                            selected = day in days,
                            onClick = { days = if (day in days) days - day else days + day },
                            label = { Text(day.getDisplayName(TextStyle.SHORT, locale)) },
                        )
                    }
                }
                Text(
                    stringResource(R.string.jobs_page_edit_days_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (form.prompt != null) {
                    AppTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        labelText = stringResource(R.string.jobs_page_edit_prompt),
                        isError = promptMissing,
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (fields.isNotEmpty()) {
                    Text(
                        stringResource(R.string.jobs_page_edit_pins_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                refusal?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                AppQuietButton(onClick = onEditInChat) {
                    Text(stringResource(R.string.setting_page_scheduled_jobs_edit))
                }
            }
        },
        confirmButton = {
            AppPrimaryButton(
                enabled = fields.isNotEmpty() && !promptMissing,
                onClick = { onSave(fields) },
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
    )

    if (showTimePicker) {
        val timeState = rememberTimePickerState(
            initialHour = hour,
            initialMinute = minute,
            is24Hour = DateFormat.is24HourFormat(LocalContext.current),
        )
        TimePickerDialog(
            onDismissRequest = { showTimePicker = false },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    hour = timeState.hour
                    minute = timeState.minute
                    showTimePicker = false
                }) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showTimePicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            title = { Text(stringResource(R.string.jobs_page_edit_time)) },
            containerColor = MaterialTheme.appSurfaces.card,
        ) {
            TimePicker(state = timeState)
        }
    }
}
