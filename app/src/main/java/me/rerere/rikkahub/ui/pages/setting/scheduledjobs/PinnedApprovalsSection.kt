package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity
import me.rerere.rikkahub.data.pins.PinKind
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.pages.chat.authenticateOwner
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/**
 * The job page's "Allowed while you're away": its pinned approvals, the reads it may be allowed
 * (Notifications and SMS; Contacts and Call log under More) and the calls he approved once that
 * he can pin. Every pin asks for his fingerprint or the phone's PIN first. [refreshKey] changes
 * whenever the job is edited, which voids the pins.
 */
@Composable
internal fun PinnedApprovalsSection(jobId: String, refreshKey: Any?, vm: PinnedApprovalsVM = koinViewModel()) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val buffer = koinInject<BiometricResultBuffer>()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(JobPinsState()) }
    var showMore by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<PinOutcome?>(null) }
    val settings by koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.collectAsStateWithLifecycle()
    val myServers = settings.networkSetting.myServers
    LaunchedEffect(jobId, refreshKey) { state = vm.loadJob(jobId) }
    val authTitle = stringResource(R.string.pins_auth_title)
    val authenticate: suspend () -> Boolean = { authenticateOwner(context, buffer, authTitle) }
    fun act(block: suspend () -> PinOutcome) {
        scope.launch {
            outcome = block()
            state = vm.loadJob(jobId)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.pins_section_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val exactPins = state.pins.filter { it.kind == PinKind.EXACT.value }
        if (state.pins.isEmpty()) {
            Text(stringResource(R.string.pins_none), style = MaterialTheme.typography.bodyMedium)
        }
        if (exactPins.isNotEmpty()) {
            Text(stringResource(R.string.pins_pinned_title), style = MaterialTheme.typography.labelLarge)
            exactPins.forEach { pin ->
                PinCallRow(pinLabel(resources, pin.tool, pin.argsCanonical), pin.argsCanonical.orEmpty()) {
                    AppQuietButton(onClick = { act { vm.revoke(pin.id); PinOutcome.PINNED } }) {
                        Text(stringResource(R.string.pins_revoke), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        Text(stringResource(R.string.pins_reads_title), style = MaterialTheme.typography.labelLarge)
        Text(
            stringResource(R.string.pins_reads_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PinReadGroup.entries.filter { !it.more || showMore }.forEach { group ->
            val groupPins = state.pins.filter { it.kind == PinKind.READ.value && it.tool in group.tools }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(group.labelRes()), modifier = Modifier.weight(1f))
                if (group.isPinnedIn(state.pins)) {
                    AppQuietButton(onClick = { act { groupPins.forEach { vm.revoke(it.id) }; PinOutcome.PINNED } }) {
                        Text(stringResource(R.string.pins_revoke), color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    AppQuietButton(onClick = { act { vm.pinReads(jobId, group.tools, state.shownHash, authenticate) } }) {
                        Text(stringResource(R.string.pins_allow))
                    }
                }
            }
        }
        AppQuietButton(onClick = { showMore = !showMore }) {
            Text(stringResource(if (showMore) R.string.pins_less else R.string.pins_more))
        }

        if (state.candidates.isNotEmpty()) {
            Text(stringResource(R.string.pins_candidates_title), style = MaterialTheme.typography.labelLarge)
            Text(
                stringResource(R.string.pins_candidates_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.candidates.forEach { candidate ->
                PinCallRow(pinLabel(resources, candidate.tool, candidate.argsJson), candidate.argsJson) {
                    if (pinNeedsHisNetwork(candidate, myServers)) {
                        // A job runs unattended: his own servers are out of its reach, so this pin
                        // could never run (blocked_address). Said instead of offered.
                        Text(
                            stringResource(R.string.pins_my_server_unattended),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        AppQuietButton(onClick = { act { vm.pinExact(jobId, candidate, state.shownHash, authenticate) } }) {
                            Text(stringResource(R.string.pins_pin))
                        }
                    }
                }
            }
        }
        val problem = when (outcome) {
            PinOutcome.NOT_PINNED -> R.string.pins_not_pinned
            PinOutcome.JOB_CHANGED -> R.string.pins_job_changed
            else -> null
        }
        problem?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** One exact call, shown whole: its label, then every argument as stored. */
@Composable
internal fun PinCallRow(label: String, argsJson: String, action: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest, MaterialTheme.shapes.extraSmall)
            .padding(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            action()
        }
        if (argsJson.isNotBlank()) {
            Text(argsJson, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

internal fun PinReadGroup.labelRes(): Int = when (this) {
    PinReadGroup.NOTIFICATIONS -> R.string.pins_read_notifications
    PinReadGroup.SMS -> R.string.pins_read_sms
    PinReadGroup.EMAIL -> R.string.pins_read_email
    PinReadGroup.CONTACTS -> R.string.pins_read_contacts
    PinReadGroup.CALL_LOG -> R.string.pins_read_call_log
}

/** A pin as he reads it: "Fetch: <url>", "Run: <command>", "Read: SMS". */
internal fun pinLabel(resources: Resources, tool: String, argsJson: String?): String {
    val args = try {
        argsJson?.let { Json.parseToJsonElement(it) as? JsonObject }
    } catch (e: kotlinx.serialization.SerializationException) {
        android.util.Log.w("PinnedApprovals", "pin arguments unreadable", e)
        null
    }
    fun arg(name: String) = (args?.get(name) as? JsonPrimitive)?.contentOrNull
    return when (tool) {
        "web_fetch" -> resources.getString(R.string.pins_kind_fetch, arg("url").orEmpty())
        "termux_run_command" -> resources.getString(R.string.pins_kind_run, arg("command").orEmpty())
        else -> PinReadGroup.entries.firstOrNull { tool in it.tools }
            ?.let { resources.getString(R.string.pins_kind_read, resources.getString(it.labelRes())) }
            ?: tool
    }
}

/** A pin row of Settings › Pinned approvals. */
@Composable
internal fun PinnedGrantRow(pin: PinnedGrantEntity, jobName: String?, onRevoke: () -> Unit) {
    val resources = LocalResources.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        jobName?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        PinCallRow(pinLabel(resources, pin.tool, pin.argsCanonical), pin.argsCanonical.orEmpty()) {
            AppQuietButton(onClick = onRevoke) {
                Text(stringResource(R.string.pins_revoke), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
