package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.askPolicyOf
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduleShape
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.parseSchedule
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.summariseSchedule

/** The tools whose call sets when a job runs. */
private val JOB_TOOLS = setOf("schedule_job", "edit_job")

/** When a job call would run its job, or null when the call does not set that. */
internal fun jobScheduleOf(toolName: String, args: JsonElement?): ScheduleShape? {
    val obj = (args as? JsonObject)?.takeIf { toolName in JOB_TOOLS } ?: return null
    fun primitive(key: String) = obj[key] as? JsonPrimitive
    val cron = primitive("cron_expression")?.contentOrNull?.takeIf { it.isNotBlank() }
    val at = primitive("at_unix_ms")?.longOrNull
    if (cron == null && at == null) return null
    // An edit may leave the type out: the field it sends says which one it is.
    val type = primitive("schedule_type")?.contentOrNull ?: if (cron != null) "cron" else "once"
    return parseSchedule(type, at, cron)
}

/**
 * A job call's card in plain words: when it runs, and who answers when one of its tools needs an
 * OK. The call's own cron line, time zone and limits are listed with its other arguments.
 */
@Composable
internal fun JobApprovalNote(toolName: String, args: JsonElement) {
    if (toolName !in JOB_TOOLS) return
    jobScheduleOf(toolName, args)?.let { NoteLine(stringResource(R.string.job_approval_runs, summariseSchedule(it))) }
    val policy = ((args as? JsonObject)?.get("ask_policy") as? JsonPrimitive)?.contentOrNull
    // An edit that does not name the policy leaves it as it is.
    if (toolName == "schedule_job" || policy != null) {
        NoteLine(stringResource(if (askPolicyOf(policy) != null) R.string.job_approval_asks else R.string.job_approval_fails))
    }
}

@Composable
private fun NoteLine(text: String) {
    Text(text = text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
}
