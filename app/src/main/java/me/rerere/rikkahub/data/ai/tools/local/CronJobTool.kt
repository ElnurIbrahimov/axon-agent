package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.telegram.DELIVER_TO_TELEGRAM
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.service.CronExpressionParser
import me.rerere.rikkahub.service.CronJobScheduler
import java.time.ZoneId

private fun textPart(s: String) = listOf(UIMessagePart.Text(s))

/**
 * LLM callers commonly fill unused optional string filters with "" — blank must mean
 * "no filter". Relayed verbatim, "" produced a tag LIKE pattern requiring two consecutive
 * commas in the padded tag list (never matches), and a mode equality `mode = ''` (never
 * matches): every `list_jobs` call with blank filters silently returned zero jobs, so the
 * model concluded scheduled jobs did not exist.
 */
internal fun String?.blankToNullFilter(): String? = this?.takeIf { it.isNotBlank() }

private fun errEnvelope(code: String, detail: String, extra: JsonObject? = null): String =
    buildJsonObject {
        put("error", code)
        put("detail", detail)
        extra?.forEach { (k, v) -> put(k, v) }
    }.toString()

/**
 * Pure validator for schedule_job inputs. Returns null on success, a structured error
 * on the first failed check. Order of checks matters — we want to return the most
 * specific error possible (e.g. invalid_cron before bounds_inverted, since a malformed
 * cron expression makes bounds checking moot).
 */
object ScheduleJobValidator {
    data class ValidationError(val code: String, val detail: String, val extra: JsonObject? = null)

    fun validate(input: JsonObject, knownToolNames: List<String>): ValidationError? =
        validateContent(input, knownToolNames) ?: validateSchedule(input) ?: validateLimits(input)

    /** Name, mode and the prompt or actions (known tools, hardline floor). Shared with edit_job. */
    fun validateContent(input: JsonObject, knownToolNames: List<String>): ValidationError? {
        val name = (input["name"] as? JsonPrimitive)?.contentOrNull
        if (name.isNullOrBlank() || name.length > 80) return ValidationError("bad_name", "name required, ≤80 chars")

        val mode = (input["mode"] as? JsonPrimitive)?.contentOrNull
        if (mode != "llm" && mode != "direct") return ValidationError("bad_mode", "mode must be 'llm' or 'direct'")

        // Mode-specific
        val prompt = (input["prompt"] as? JsonPrimitive)?.contentOrNull
        val actions = input["actions"] as? kotlinx.serialization.json.JsonArray
        when (mode) {
            "llm" -> {
                if (prompt.isNullOrBlank() || actions != null)
                    return ValidationError("mutual_exclusive", "mode='llm' requires prompt and forbids actions")
                if (prompt.length > 4000)
                    return ValidationError("prompt_too_long",
                        "prompt capped at 4000 chars (got ${prompt.length})")
            }
            "direct" -> {
                if (actions == null || prompt != null)
                    return ValidationError("mutual_exclusive", "mode='direct' requires actions and forbids prompt")
                if (actions.isEmpty())
                    return ValidationError("empty_actions", "mode='direct' requires non-empty actions array")
                if (actions.size > 50)
                    return ValidationError("too_many_actions",
                        "actions array capped at 50 (got ${actions.size})")
                for ((idx, el) in actions.withIndex()) {
                    if (el !is JsonObject) return ValidationError("bad_action_shape", "action $idx is not an object")
                    val toolName = (el["tool"] as? JsonPrimitive)?.contentOrNull
                        ?: return ValidationError("missing_tool", "action $idx missing tool")
                    val args = el["args"] as? JsonObject
                        ?: return ValidationError("missing_args", "action $idx missing args object")
                    if (toolName !in knownToolNames) {
                        // An mcp_ name that is missing is a connection/scope
                        // problem, not a typo: say what the namespace actually means.
                        val detail = if (toolName.startsWith("mcp_")) {
                            "tool '$toolName' is an MCP tool and is only callable while its " +
                                "server is connected and enabled for this assistant " +
                                "(names look like mcp_<server>_<tool>; check Settings > MCP)"
                        } else {
                            "tool '$toolName' not registered for assistant"
                        }
                        return ValidationError("unknown_tool", detail)
                    }
                    val hardline = HardlineCommandGuard.checkTool(toolName, args.toString())
                    if (hardline != null)
                        return ValidationError("hardline_blocked", "action $idx: $hardline")
                }
            }
        }

        return null
    }

    /** schedule_type and its expression or instant. */
    fun validateSchedule(input: JsonObject): ValidationError? {
        val scheduleType = (input["schedule_type"] as? JsonPrimitive)?.contentOrNull
        if (scheduleType != "once" && scheduleType != "cron")
            return ValidationError("bad_schedule_type", "schedule_type must be 'once' or 'cron'")
        // Type-specific
        val atUnixMs = (input["at_unix_ms"] as? JsonPrimitive)?.longOrNull
        val cronExpression = (input["cron_expression"] as? JsonPrimitive)?.contentOrNull
        when (scheduleType) {
            "once" -> {
                if (atUnixMs == null || cronExpression != null)
                    return ValidationError("mutual_exclusive", "schedule_type='once' requires at_unix_ms and forbids cron_expression")
            }
            "cron" -> {
                if (cronExpression.isNullOrBlank() || atUnixMs != null)
                    return ValidationError("mutual_exclusive", "schedule_type='cron' requires cron_expression and forbids at_unix_ms")
                CronExpressionParser.parse(cronExpression).onFailure {
                    return ValidationError("invalid_cron", it.message ?: "cron parse failed",
                        buildJsonObject {
                            put("examples", buildJsonArray {
                                add("0 9 * * MON-FRI"); add("@every 30m"); add("*/15 * * * *"); add("@daily")
                            })
                        })
                }
                CronExpressionParser.unevenEveryReason(cronExpression)?.let {
                    return ValidationError("uneven_every", it)
                }
            }
        }

        return null
    }

    /** The window, timezone, run caps and catch-up policy. Shared with edit_job. */
    fun validateLimits(input: JsonObject): ValidationError? {
        // Bounds (cron only)
        val startAt = (input["start_at_unix_ms"] as? JsonPrimitive)?.longOrNull
        val endAt = (input["end_at_unix_ms"] as? JsonPrimitive)?.longOrNull
        if (endAt != null && startAt != null && endAt <= startAt)
            return ValidationError("bounds_inverted", "end_at_unix_ms must be > start_at_unix_ms")
        if (endAt != null && endAt < System.currentTimeMillis())
            return ValidationError("bounds_past", "end_at_unix_ms is in the past")

        // Timezone
        val tz = (input["timezone"] as? JsonPrimitive)?.contentOrNull
        if (!tz.isNullOrBlank() && runCatching { ZoneId.of(tz) }.isFailure)
            return ValidationError("bad_timezone", "unknown IANA zone: '$tz'")

        // max_runs — capped at MAX_HISTORY_RETENTION so a job's target is always within
        // what historyRetentionFor() will keep; above that, run-history trim would cap
        // countSuccessful() below max_runs and the job would fire forever instead of
        // stopping at its configured count.
        val maxRuns = (input["max_runs"] as? JsonPrimitive)?.intOrNull
        if (maxRuns != null && maxRuns < 1)
            return ValidationError("max_runs_invalid", "max_runs must be >= 1")
        if (maxRuns != null && maxRuns > me.rerere.rikkahub.service.MAX_HISTORY_RETENTION)
            return ValidationError("max_runs_invalid",
                "max_runs must be <= ${me.rerere.rikkahub.service.MAX_HISTORY_RETENTION}")

        // Daily cap (cost control).
        val maxRunsPerDay = (input["max_runs_per_day"] as? JsonPrimitive)?.intOrNull
        if (maxRunsPerDay != null && maxRunsPerDay < 1)
            return ValidationError("max_runs_per_day_invalid", "max_runs_per_day must be >= 1")
        if (maxRunsPerDay != null && maxRunsPerDay > 1_440)
            return ValidationError("max_runs_per_day_invalid", "max_runs_per_day must be <= 1440")

        // catchup
        val catchup = (input["catchup"] as? JsonPrimitive)?.contentOrNull
        if (catchup != null && catchup !in setOf("skip", "fire_once", "fire_all"))
            return ValidationError("bad_catchup", "catchup must be 'skip', 'fire_once', or 'fire_all'")

        // Tags — comma-joined; reject anything that would break the LIKE query
        val tags = input["tags"] as? kotlinx.serialization.json.JsonArray
        tags?.forEach { tag ->
            val v = (tag as? JsonPrimitive)?.contentOrNull ?: return ValidationError("bad_tag", "tag is not a string")
            if (!v.matches(Regex("^[a-z0-9-]{1,40}$")))
                return ValidationError("bad_tag", "tag '$v' must be lowercase alphanumeric or dash, ≤40 chars")
        }

        return null
    }

    /**
     * Non-fatal cost warnings surfaced in the tool response BEFORE
     * a short-cadence job is saved (the model/user sees the estimated daily call count).
     */
    fun costWarnings(input: JsonObject): List<String> {
        val scheduleType = (input["schedule_type"] as? JsonPrimitive)?.contentOrNull ?: return emptyList()
        val cronExpression = (input["cron_expression"] as? JsonPrimitive)?.contentOrNull
        val timezone = (input["timezone"] as? JsonPrimitive)?.contentOrNull
        val estimate = me.rerere.rikkahub.service.estimateRunsPerDay(
            scheduleType = scheduleType,
            cronExpression = cronExpression,
            timezone = timezone,
        ) ?: return emptyList()
        val warning = me.rerere.rikkahub.service.dailyRunEstimateWarning(
            scheduleType = scheduleType,
            cronExpression = cronExpression,
            timezone = timezone,
        )
        return if (warning != null) listOf(warning) else listOf("Estimated runs per day: $estimate")
    }
}

// ---------- Tool factories ----------

private fun jobToJson(j: ScheduledJobEntity): JsonObject = buildJsonObject {
    put("id", j.id); put("name", j.name); put("description", j.description)
    put("assistant_id", j.assistantId)
    put("mode", j.mode); j.prompt?.let { put("prompt", it) }
    j.actionsJson?.let { put("actions", kotlinx.serialization.json.Json.parseToJsonElement(it)) }
    put("schedule_type", j.scheduleType)
    j.atUnixMs?.let { put("at_unix_ms", it) }
    j.cronExpression?.let { put("cron_expression", it) }
    j.timezone?.let { put("timezone", it) }
    j.startAtUnixMs?.let { put("start_at_unix_ms", it) }
    j.endAtUnixMs?.let { put("end_at_unix_ms", it) }
    j.maxRuns?.let { put("max_runs", it) }
    j.maxRunsPerDay?.let { put("max_runs_per_day", it) }
    put("runs_so_far", j.runsSoFar)
    put("catchup", j.catchup)
    j.tags?.let {
        put("tags", buildJsonArray { it.split(",").filter { t -> t.isNotBlank() }.forEach { t -> add(t) } })
    }
    put("enabled", j.enabled)
    put("created_at_ms", j.createdAtMs)
    j.lastRunAtMs?.let { put("last_run_at_ms", it) }
    // Report the COMPUTED next fire (null when paused / maxed /
    // ended / already-fired once) instead of the persisted value, which goes stale on pause
    // and made the model tell the user about a run that will never happen.
    me.rerere.rikkahub.service.CronJobScheduler.nextRunMs(j, System.currentTimeMillis())?.let {
        put("next_run_at_ms", it)
    }
}

fun scheduleJobTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    /** The user's current assistant id, for a caller that does not say which assistant it is. */
    currentAssistantId: () -> String,
    knownToolNamesProvider: () -> List<String>,
    /** Who is scheduling: the assistant, and whether it is his Telegram chat (deliver_to defaults there). */
    invocationContext: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext? = null,
): Tool = Tool(
    name = "schedule_job",
    description = """
        Schedule a recurring or one-shot job. Two modes: 'llm' (sends the prompt to an
        assistant at fire time, model decides what to do) and 'direct' (runs a fixed list
        of tool calls at fire time, no LLM, no tokens, deterministic).
        Two timing types: 'once' (single absolute timestamp) and 'cron' (5-field cron
        expression with aliases like @hourly, @daily, @every 30m).

        Pick 'direct' when the action is a fixed side effect ('post good morning every
        8am', 'screenshot every hour'). Free, fast, predictable.
        Pick 'llm' when the action requires reasoning ('if the battery is low, tell me',
        'check the weather and say what to wear').

        A job runs while the user is away, so it may use only tools that run unattended.
        Reading his notifications, SMS or email, running a command or fetching a URL needs
        an approval he pins on the job himself in Settings, Scheduled jobs (no tool can pin).
        deliver_to: 'telegram' makes the app send the job's answer to his own Telegram chat;
        'app' (default) keeps it in the app. Never call telegram_send_message inside a job.
        ask_policy: 'ask' parks a refused call for his approve/deny tap; 'deny' (default)
        fails it.

        Cron examples: '0 9 * * MON-FRI' (weekdays 9am), '*/15 * * * *' (every 15 min),
        '@every 2h' (every 2h), '@daily' (midnight), '0 0 1 * *' (first of every month).
        Timezone defaults to the device's; pass an IANA id to override.

        catchup controls missed-window behavior on reboot/process kill: 'skip',
        'fire_once' (DEFAULT), 'fire_all' (capped at 20).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type","string") })
                put("description", buildJsonObject { put("type","string") })
                put("tags", buildJsonObject { put("type","array"); put("items", buildJsonObject { put("type","string") }) })
                put("assistant_id", buildJsonObject { put("type","string") })
                put("mode", buildJsonObject { put("type","string"); put("enum", buildJsonArray { add("llm"); add("direct") }) })
                put("prompt", buildJsonObject { put("type","string") })
                put("actions", buildJsonObject {
                    put("type","array")
                    put("items", buildJsonObject {
                        put("type","object")
                        put("properties", buildJsonObject {
                            put("tool", buildJsonObject { put("type","string") })
                            put("args", buildJsonObject { put("type","object") })
                        })
                        put("required", buildJsonArray { add("tool"); add("args") })
                    })
                })
                put("schedule_type", buildJsonObject { put("type","string"); put("enum", buildJsonArray { add("once"); add("cron") }) })
                put("at_unix_ms", buildJsonObject { put("type","integer") })
                put("cron_expression", buildJsonObject { put("type","string") })
                put("timezone", buildJsonObject { put("type","string") })
                put("start_at_unix_ms", buildJsonObject { put("type","integer") })
                put("end_at_unix_ms", buildJsonObject { put("type","integer") })
                put("max_runs", buildJsonObject { put("type","integer"); put("minimum", 1); put("maximum", me.rerere.rikkahub.service.MAX_HISTORY_RETENTION) })
                put("max_runs_per_day", buildJsonObject { put("type","integer"); put("minimum", 1); put("maximum", 1440) })
                put("catchup", buildJsonObject { put("type","string"); put("enum", buildJsonArray { add("skip"); add("fire_once"); add("fire_all") }) })
                put("ask_policy", ASK_POLICY_SCHEMA)
                put("deliver_to", DELIVER_TO_SCHEMA)
            },
            required = listOf("name","mode","schedule_type"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        ScheduleJobValidator.validate(obj, knownToolNamesProvider())?.let { err ->
            return@Tool textPart(errEnvelope(err.code, err.detail, err.extra))
        }
        val mode = obj["mode"]!!.jsonPrimitive.content
        val scheduleType = obj["schedule_type"]!!.jsonPrimitive.content
        val assistantId = scheduleAssistantFor(
            requested = (obj["assistant_id"] as? JsonPrimitive)?.contentOrNull,
            caller = invocationContext?.callerAssistantId,
            current = currentAssistantId(),
        ) ?: return@Tool textPart(
            errEnvelope("foreign_assistant", "a job can only be scheduled for the assistant that schedules it"),
        )
        val tagsCsv = (obj["tags"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(",")
        val nowMs = System.currentTimeMillis()

        val job = ScheduledJobEntity(
            id = Uuid.random().toString(),
            name = obj["name"]!!.jsonPrimitive.content,
            description = (obj["description"] as? JsonPrimitive)?.contentOrNull?.take(500),
            assistantId = assistantId,
            scheduleType = scheduleType,
            atUnixMs = (obj["at_unix_ms"] as? JsonPrimitive)?.longOrNull,
            cronExpression = (obj["cron_expression"] as? JsonPrimitive)?.contentOrNull,
            timezone = (obj["timezone"] as? JsonPrimitive)?.contentOrNull,
            startAtUnixMs = (obj["start_at_unix_ms"] as? JsonPrimitive)?.longOrNull,
            endAtUnixMs = (obj["end_at_unix_ms"] as? JsonPrimitive)?.longOrNull,
            maxRuns = (obj["max_runs"] as? JsonPrimitive)?.intOrNull,
            maxRunsPerDay = (obj["max_runs_per_day"] as? JsonPrimitive)?.intOrNull,
            catchup = (obj["catchup"] as? JsonPrimitive)?.contentOrNull ?: "fire_once",
            mode = mode,
            prompt = (obj["prompt"] as? JsonPrimitive)?.contentOrNull,
            actionsJson = (obj["actions"] as? kotlinx.serialization.json.JsonArray)?.toString(),
            tags = tagsCsv,
            enabled = true,
            createdAtMs = nowMs,
            askPolicy = askPolicyOf((obj["ask_policy"] as? JsonPrimitive)?.contentOrNull),
            // Asked for from his Telegram chat, a job answers there unless told otherwise.
            deliverTo = deliverToOf(
                (obj["deliver_to"] as? JsonPrimitive)?.contentOrNull
                    ?: if (invocationContext?.isOwnerChannel == true) DELIVER_TO_TELEGRAM else null,
            ),
        )
        repo.upsert(job)
        scheduler.schedule(job)
        // Surface the daily-call estimate/warning in the save
        // response so a short-cadence job is created with the cost in view.
        val costWarnings = ScheduleJobValidator.costWarnings(obj)
        // Read the row back from the repository: an upsert that silently
        // failed would otherwise look like a scheduled job the user can rely on. deletes below
        // already do this; creates did not.
        val stored = repo.getById(job.id)
        textPart(buildJsonObject {
            put("job", jobToJson(job))
            if (costWarnings.isNotEmpty()) {
                put("cost_warning", costWarnings.joinToString(" "))
            }
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(stored != null, true)).toString())
    },
)

fun listJobsTool(repo: ScheduledJobRepository): Tool = Tool(
    name = "list_jobs",
    parallelSafe = true,
    description = "List scheduled jobs. Optional filters: tag, mode, enabled.".trimIndent(),
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("tag", buildJsonObject { put("type","string") })
            put("mode", buildJsonObject { put("type","string"); put("enum", buildJsonArray { add("llm"); add("direct") }) })
            put("enabled", buildJsonObject { put("type","boolean") })
        })
    },
    execute = { input ->
        val obj = input.jsonObject
        val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull.blankToNullFilter()
        val mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull.blankToNullFilter()
        val enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull
        val rows = repo.listFiltered(tag, mode, enabled)
        textPart(buildJsonObject {
            put("jobs", buildJsonArray { rows.forEach { add(jobToJson(it)) } })
        }.toString())
    },
)

fun deleteJobTool(
    repo: ScheduledJobRepository,
    runRepo: ScheduledJobRunRepository,
    scheduler: CronJobScheduler,
): Tool = Tool(
    name = "delete_job",
    description = "Permanently delete a scheduled job and its run history.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type","string") })
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        scheduler.cancel(id)
        runRepo.deleteAllForJob(id)
        repo.deleteById(id)
        // Readback: the row is gone (or it never existed, which the earlier
        // not_found path would have caught). Anything still present is a real failure.
        val stillThere = repo.getById(id) != null
        textPart(buildJsonObject { put("id", id) }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(!stillThere, true)).toString())
    },
)

fun pauseJobTool(repo: ScheduledJobRepository, scheduler: CronJobScheduler): Tool = Tool(
    name = "pause_job",
    description = "Pause a job — keeps the row but stops future fires until resume_job.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        repo.update(job.copy(enabled = false))
        scheduler.cancel(id)
        // Readback: the row really is disabled now.
        val disabled = repo.getById(id)?.enabled == false
        textPart(buildJsonObject { put("id", id) }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(disabled, true)).toString())
    },
)

fun resumeJobTool(repo: ScheduledJobRepository, scheduler: CronJobScheduler): Tool = Tool(
    name = "resume_job",
    description = "Resume a paused job — re-enables future fires.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        // A terminal job (window ended) used to "resume" successfully and then
        // silently re-disable on the next fire; refuse honestly instead.
        if (CronJobScheduler.nextRunMs(job, System.currentTimeMillis()) == null) {
            return@Tool textPart(
                errEnvelope(
                    "terminal",
                    "job '$id' has no upcoming run (its schedule window ended); edit the schedule before resuming",
                ),
            )
        }
        val updated = job.copy(enabled = true)
        repo.update(updated)
        scheduler.schedule(updated)
        // Readback: the row is enabled again.
        val enabledNow = repo.getById(id)?.enabled == true
        textPart(buildJsonObject { put("id", id) }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(enabledNow, true)).toString())
    },
)

/**
 * Pure field application for edit_job: only the fields PRESENT in the
 * object change; id / runsSoFar / lastRunAtMs survive by construction. Unknown keys are
 * ignored (unsupplied fields keep their values; clearing needs an explicit null-equivalent).
 */
/**
 * The create-time rules for an edited job: its content (mode, prompt or actions - tools known,
 * hardline floor) and its limits (run caps, timezone, catch-up). The schedule itself is checked
 * by edit_job (a stored legacy expression keeps working). A window that already ended only
 * counts when the edit sets it, so renaming an old job still works.
 */
internal fun validateJobEdit(
    updated: ScheduledJobEntity,
    edit: JsonObject,
    knownToolNames: List<String>,
): ScheduleJobValidator.ValidationError? {
    val actions = updated.actionsJson?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
    // Actions the edit did not touch were accepted when they were written; judge only new ones.
    val known = if ("actions" in edit || "mode" in edit) {
        knownToolNames
    } else {
        knownToolNames + (actions as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("tool") as? JsonPrimitive)?.contentOrNull }
    }
    val input = buildJsonObject {
        put("name", updated.name)
        put("mode", updated.mode)
        updated.prompt?.let { put("prompt", it) }
        actions?.let { put("actions", it) }
        updated.timezone?.let { put("timezone", it) }
        if ("start_at_unix_ms" in edit) updated.startAtUnixMs?.let { put("start_at_unix_ms", it) }
        if ("end_at_unix_ms" in edit) updated.endAtUnixMs?.let { put("end_at_unix_ms", it) }
        updated.maxRuns?.let { put("max_runs", it) }
        updated.maxRunsPerDay?.let { put("max_runs_per_day", it) }
        updated.catchup?.let { put("catchup", it) }
    }
    return ScheduleJobValidator.validateContent(input, known) ?: ScheduleJobValidator.validateLimits(input)
}

/**
 * The assistant a new job runs as: the caller's. Another assistant's id is refused (null) - its
 * tool surface is not the caller's to borrow. An unknown caller keeps the old fallback.
 */
internal fun scheduleAssistantFor(requested: String?, caller: String?, current: String): String? = when {
    caller == null -> requested ?: current
    requested == null || requested == caller -> caller
    else -> null
}

private val ASK_POLICY_SCHEMA = buildJsonObject {
    put("type", "string")
    put("enum", buildJsonArray { add("ask"); add("deny") })
    put("description", "'ask' parks a refused call for his approve/deny tap; 'deny' (default) fails it")
}

private val DELIVER_TO_SCHEMA = buildJsonObject {
    put("type", "string")
    put("enum", buildJsonArray { add("app"); add(DELIVER_TO_TELEGRAM) })
    put("description", "'telegram': the app sends the job's answer to his own Telegram chat; 'app' (default) keeps it in the app")
}

/** ask_policy as stored: "ask", or null for "deny" and anything else. */
internal fun askPolicyOf(value: String?): String? = if (value == "ask") "ask" else null

/** deliver_to as stored: "telegram", or null for "app" and anything else. */
internal fun deliverToOf(value: String?): String? = if (value == DELIVER_TO_TELEGRAM) DELIVER_TO_TELEGRAM else null

internal fun applyJobEdit(job: ScheduledJobEntity, obj: JsonObject): ScheduledJobEntity {
    fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
    fun long(key: String) = (obj[key] as? JsonPrimitive)?.longOrNull
    fun int(key: String) = (obj[key] as? JsonPrimitive)?.intOrNull
    var updated = job
    str("name")?.takeIf { it.isNotBlank() }?.let { updated = updated.copy(name = it) }
    if ("description" in obj) updated = updated.copy(description = str("description")?.take(500))
    str("schedule_type")?.let { updated = updated.copy(scheduleType = it) }
    if ("at_unix_ms" in obj) updated = updated.copy(atUnixMs = long("at_unix_ms"))
    if ("cron_expression" in obj) updated = updated.copy(cronExpression = str("cron_expression"))
    if ("timezone" in obj) updated = updated.copy(timezone = str("timezone"))
    if ("start_at_unix_ms" in obj) updated = updated.copy(startAtUnixMs = long("start_at_unix_ms"))
    if ("end_at_unix_ms" in obj) updated = updated.copy(endAtUnixMs = long("end_at_unix_ms"))
    if ("max_runs" in obj) updated = updated.copy(maxRuns = int("max_runs"))
    str("catchup")?.let { updated = updated.copy(catchup = it) }
    // "ask" parks blocked runs for an approve/deny tap; "deny" (or
    // null) keeps the historic immediate-failure behavior.
    str("ask_policy")?.takeIf { it == "ask" || it == "deny" }?.let {
        updated = updated.copy(askPolicy = askPolicyOf(it))
    }
    str("deliver_to")?.takeIf { it == "app" || it == DELIVER_TO_TELEGRAM }?.let {
        updated = updated.copy(deliverTo = deliverToOf(it))
    }
    str("mode")?.let { updated = updated.copy(mode = it) }
    if ("prompt" in obj) updated = updated.copy(prompt = str("prompt"))
    if ("actions" in obj) {
        updated = updated.copy(
            actionsJson = (obj["actions"] as? kotlinx.serialization.json.JsonArray)?.toString(),
        )
    }
    if ("tags" in obj) {
        val tagsCsv = (obj["tags"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.joinToString(",")
        updated = updated.copy(tags = tagsCsv)
    }
    return updated
}

/** What saving an edit to a job came to: the row as stored, or why it was refused (edit_job's error envelope). */
internal sealed interface JobEditOutcome {
    data class Saved(val updated: ScheduledJobEntity) : JobEditOutcome
    data class Refused(val code: String, val detail: String, val extra: JsonObject? = null) : JobEditOutcome
}

/**
 * The one way a job is edited in place, for edit_job and the job screen alike. Only the fields
 * present in [obj] change (edit_job's names); they are checked as at creation, a schedule with no
 * upcoming run is refused before anything is stored, and the stored edit re-arms the job without
 * stopping a fire that is running (the run's end re-arms from the edited row). Storing goes through
 * [ScheduledJobRepository.update], so a new time, prompt or anything else the job's approvals were
 * given for cancels them.
 */
internal suspend fun saveJobEdit(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    job: ScheduledJobEntity,
    obj: JsonObject,
    knownToolNames: () -> List<String>,
): JobEditOutcome {
    val updated = applyJobEdit(job, obj)
    validateJobEdit(updated, obj, knownToolNames())?.let { err ->
        return JobEditOutcome.Refused(err.code, err.detail, err.extra)
    }
    // Only a newly supplied expression is checked: a stored legacy one keeps working.
    if ("cron_expression" in obj) {
        updated.cronExpression?.let(CronExpressionParser::unevenEveryReason)?.let { reason ->
            return JobEditOutcome.Refused("uneven_every", reason)
        }
    }
    // A schedule that cannot produce an upcoming run is refused BEFORE persisting:
    // the caller fixes the expression instead of the job silently disabling itself.
    val now = System.currentTimeMillis()
    val next = runCatching { CronJobScheduler.nextRunMs(updated, now) }.getOrElse { failure ->
        return JobEditOutcome.Refused("invalid_schedule", "the new schedule could not be parsed: ${failure.message}")
    }
    if (next == null && updated.enabled) {
        return JobEditOutcome.Refused(
            "no_upcoming_run",
            "the new schedule has no upcoming run; disable the job or fix its window",
        )
    }
    repo.update(updated)
    // A job editing itself mid-run must not replace (cancel) its own running fire: the run's
    // end re-arms from the edited row.
    if (updated.enabled) scheduler.schedule(updated, replaceRunning = false) else scheduler.cancel(updated.id)
    return JobEditOutcome.Saved(updated)
}

fun editJobTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    knownToolNamesProvider: () -> List<String> = { emptyList() },
): Tool = Tool(
    name = "edit_job",
    description = "Edit a scheduled job in place: pass its id plus only the fields to change. " +
        "Run history, the run counter and the last-run time are preserved; the schedule is " +
        "re-armed with the new fields. ask_policy: \"ask\" parks the run as awaiting_approval " +
        "when a tool is blocked unattended (approve/deny from the notification); \"deny\" " +
        "fails the step instead. deliver_to: \"telegram\" has the app send the job's answer to " +
        "his own Telegram chat, \"app\" keeps it in the app. actions replaces a direct job's " +
        "action list. Approvals he pinned on the job: A rename, a description or tag change " +
        "(other than the brief tag), or a pause keeps them; any other edit cancels them.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string") })
                put("name", buildJsonObject { put("type", "string") })
                put("description", buildJsonObject { put("type", "string") })
                put("schedule_type", buildJsonObject { put("type", "string") })
                put("at_unix_ms", buildJsonObject { put("type", "number") })
                put("cron_expression", buildJsonObject { put("type", "string") })
                put("timezone", buildJsonObject { put("type", "string") })
                put("start_at_unix_ms", buildJsonObject { put("type", "number") })
                put("end_at_unix_ms", buildJsonObject { put("type", "number") })
                put("max_runs", buildJsonObject { put("type", "number") })
                put("catchup", buildJsonObject { put("type", "string") })
                put("mode", buildJsonObject { put("type", "string") })
                put("prompt", buildJsonObject { put("type", "string") })
                put("actions", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("tool", buildJsonObject { put("type", "string") })
                            put("args", buildJsonObject { put("type", "object") })
                        })
                        put("required", buildJsonArray { add("tool"); add("args") })
                    })
                })
                put("ask_policy", ASK_POLICY_SCHEMA)
                put("deliver_to", DELIVER_TO_SCHEMA)
                put(
                    "tags",
                    buildJsonObject {
                        put("type", "array")
                        // Gemini rejects array params without items (ToolSchemaArrayItemsTest).
                        put("items", buildJsonObject { put("type", "string") })
                    },
                )
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        val updated = when (val outcome = saveJobEdit(repo, scheduler, job, obj, knownToolNamesProvider)) {
            is JobEditOutcome.Refused -> return@Tool textPart(errEnvelope(outcome.code, outcome.detail, outcome.extra))
            is JobEditOutcome.Saved -> outcome.updated
        }
        // edit_job was the last deferred tool because a multi-field update
        // needs a per-field answer, not a boolean. Re-read the row and compare every field the caller
        // could have changed; report the ones that did not stick instead of a flat success.
        val stored = repo.getById(id)
        val mismatched = buildJsonArray {
            if (stored == null) {
                add("row_missing")
            } else {
                if (stored.name != updated.name) add("name")
                if (stored.prompt != updated.prompt) add("prompt")
                if (stored.assistantId != updated.assistantId) add("assistant_id")
                if (stored.scheduleType != updated.scheduleType) add("schedule_type")
                if (stored.atUnixMs != updated.atUnixMs) add("at")
                if (stored.intervalSeconds != updated.intervalSeconds) add("interval_seconds")
                if (stored.cronExpression != updated.cronExpression) add("cron_expression")
                if (stored.timezone != updated.timezone) add("timezone")
                if (stored.enabled != updated.enabled) add("enabled")
                if (stored.mode != updated.mode) add("mode")
                if (stored.maxRuns != updated.maxRuns) add("max_runs")
            }
        }
        textPart(buildJsonObject {
            put("id", id)
            if (mismatched.isNotEmpty()) put("mismatched_fields", mismatched)
        }.withEffect(
            if (stored != null && mismatched.isEmpty()) {
                me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            } else {
                me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            },
        ).toString())
    },
)

fun triggerJobNowTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
): Tool = Tool(
    name = "trigger_job_now",
    description = "Manually fire a scheduled job immediately. Goes through the normal worker (HARDLINE checks, history row, concurrent-skip semantics). Does NOT affect the regular schedule.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        if (!job.enabled) {
            return@Tool textPart(errEnvelope("job_disabled",
                "job '$id' is paused; resume it with resume_job first"))
        }
        scheduler.triggerNow(id)
        // This used to return `run_id = Uuid.random()`, a FABRICATED
        // identifier that no row will ever carry; a caller holding it would poll for a run that
        // cannot exist. The worker writes the real row asynchronously, so the honest answer is that
        // the trigger was dispatched. Use job_history / list to observe the actual run.
        textPart(buildJsonObject {
            put("id", id)
            put("dispatched_at_ms", System.currentTimeMillis())
        }.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString())
    },
)

fun getJobHistoryTool(
    repo: ScheduledJobRepository,
    runRepo: ScheduledJobRunRepository,
): Tool = Tool(
    name = "get_job_history",
    description = "Return the most recent fires of a scheduled job, newest first.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type","string") })
                put("limit", buildJsonObject { put("type","integer"); put("minimum", 1); put("maximum", 100) })
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        val limit = (input.jsonObject["limit"] as? JsonPrimitive)?.intOrNull?.coerceIn(1, 100) ?: 20
        val rows = runRepo.getRecent(id, limit)
        textPart(buildJsonObject {
            put("runs", buildJsonArray {
                rows.forEach { r -> add(buildJsonObject {
                    put("id", r.id); put("scheduled_at_ms", r.scheduledAtMs)
                    put("started_at_ms", r.startedAtMs)
                    r.finishedAtMs?.let { put("finished_at_ms", it) }
                    put("outcome", r.outcome); put("mode", r.mode)
                    r.conversationId?.let { put("conversation_id", it) }
                    r.errorMessage?.let { put("error_message", it) }
                }) }
            })
        }.toString())
    },
)
