package me.rerere.rikkahub.automation

import me.rerere.rikkahub.data.ai.tools.withEffect
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * Phase 13 — External Automation config tools.
 *
 * Why these are LLM-callable tools instead of a Settings page in v1:
 *  * The project's existing pattern for security-critical config (Telegram bot setup,
 *    SSH host management, MCP control) is chat-driven via approval-gated tools — no new
 *    Settings page per phase.
 *  * Building a polished Compose Settings screen for the External Automation toggle adds
 *    significant scope without functional payoff: the data model is already done in
 *    [ExternalAutomationConfig], a chat tool surface is enough to flip the bits.
 *  * A future phase can add the Settings UI as polish; the data model, exported activity,
 *    receiver, and trust gate are all designed to outlive that addition.
 *
 * All four mutating tools require approval — flipping any of them changes who's allowed
 * to fire the assistant from outside the app, which is squarely a privilege-escalation
 * surface. None are eligible for "Always Allow" via [ToolApprovalDefaults.NO_ALWAYS_ALLOW]
 * in the current build, but they ARE in [ToolApprovalDefaults.ALWAYS_ASK].
 */

private fun errEnv(error: String, detail: String): List<UIMessagePart> {
    val obj = buildJsonObject {
        put("error", error)
        put("detail", detail)
    }
    return listOf(UIMessagePart.Text(obj.toString()))
}

private fun okEnv(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): List<UIMessagePart> {
    return listOf(UIMessagePart.Text(buildJsonObject(builder).toString()))
}

/** Where he keeps the caller token for a Termux script (C2): a `.key` file termux_read_file refuses. */
internal const val RUN_JOB_TOKEN_FILE = "~/.config/axon/token.key"

/**
 * The Termux line that fires job `<JOB_ID>` through RUN_JOB on this build ([packageName]): the same
 * `am broadcast --user 0 -n` form ExecDoneReceiver's wrapper runs from Termux, the receiver by its
 * full class name (the package differs from the class's), the token read from [RUN_JOB_TOKEN_FILE]
 * when it runs, never written into the command.
 */
internal fun runJobBroadcastLine(packageName: String): String =
    "am broadcast --user 0 -n $packageName/${ExternalAutomationReceiver::class.java.name} " +
        "-a ${ExternalAutomationDispatcher.ACTION_RUN_JOB} --es ${ExternalAutomationDispatcher.EXTRA_JOB_ID} <JOB_ID> " +
        "--es ${ExternalAutomationDispatcher.EXTRA_TOKEN} \"\$(cat $RUN_JOB_TOKEN_FILE)\""

fun externalAutomationStatusTool(config: ExternalAutomationConfig): Tool = Tool(
    name = "external_automation_status",
    description = """
        Read-only status of the External Automation feature: whether the master toggle is
        on, which caller packages are trusted, whether a caller token is set (never its
        value), and the most recent invocations (last 20). Use this before any mutation to
        confirm the current state to the user. run_job_broadcast is the Termux line that fires
        one of his jobs (fill in <JOB_ID>; the token is read from his own file when it runs).
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
    execute = {
        val enabled = config.enabledFlow.first()
        val trusted = config.trustedPackagesFlow.first().toList().sorted()
        val recent = config.recentInvocationsFlow.first().takeLast(20)
        // Only whether it exists: the value stays out of the model's context.
        val tokenSet = config.token() != null
        okEnv {
            put("enabled", enabled)
            putJsonArray("trusted_packages") { trusted.forEach { add(it) } }
            put("token_set", tokenSet)
            put("run_job_broadcast", runJobBroadcastLine(me.rerere.rikkahub.BuildConfig.APPLICATION_ID))
            putJsonArray("recent_invocations") {
                recent.forEach { entry ->
                    addJsonObject {
                        put("timestamp_ms", entry.timestampMs)
                        put("caller_package", entry.callerPackage)
                        put("action", entry.action)
                        put("status", entry.status)
                        if (!entry.requestId.isNullOrBlank()) put("request_id", entry.requestId)
                    }
                }
            }
        }
    },
)

fun externalAutomationSetEnabledTool(config: ExternalAutomationConfig): Tool = Tool(
    name = "external_automation_set_enabled",
    description = """
        Enable or disable the External Automation Intent API. When OFF (default), the
        exported activity and receiver reject every incoming intent, regardless of caller.
        Turning ON also requires a way to recognise the caller: Tasker, MacroDroid and adb
        must pass the caller token as the `token` extra. The owner copies it from this
        assistant's Local tools page (you never see it). A verified trusted package from
        external_automation_add_trusted_package also works.

        Approval-required: flipping this changes the device's outside-callable surface.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("enabled", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("enabled"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val enabled = args.jsonObject["enabled"]?.jsonPrimitive?.booleanOrNull
            ?: return@Tool errEnv("invalid_enabled", "enabled is required (true or false)")
        config.setEnabled(enabled)
        // Read the flag back from the DataStore; the old envelope echoed the
        // requested value. Flipping this changes the device's outside-callable surface, so reporting
        // the request rather than the state is the worst place for that habit.
        val observed = runCatching { config.isEnabled() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
            put("enabled", observed ?: enabled)
            if (observed == null) put("effect", "unknown")
        }.withEffect(
            when (observed) {
                null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                enabled -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            },
        ).toString()))
    },
)

fun externalAutomationAddTrustedPackageTool(config: ExternalAutomationConfig): Tool = Tool(
    name = "external_automation_add_trusted_package",
    description = """
        Add a caller package name to the trusted list. It only matches when Android can
        verify the caller's package, which needs the caller to opt in to sharing its
        identity; Tasker and MacroDroid don't, so for them use the caller token from this
        assistant's Local tools page instead. Untrusted callers are rejected outright.
        Approval-required.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("package_name", buildJsonObject { put("type", "string") })
            },
            required = listOf("package_name"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val pkg = args.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool errEnv("invalid_package_name", "package_name is required")
        if (pkg.isEmpty()) {
            return@Tool errEnv("invalid_package_name", "package_name may not be blank")
        }
        // Cheap sanity check on caller package format. Caller package is a Java identifier
        // path: alphanumeric + dots + underscores only. Reject anything else as malformed.
        if (!pkg.matches(Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)*$"""))) {
            return@Tool errEnv(
                "invalid_package_name",
                "package_name '$pkg' is not a valid Android package identifier"
            )
        }
        config.addTrustedPackage(pkg)
        val current = config.trustedPackagesFlow.first()
        // The DataStore re-read was already here; use it as the verdict.
        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
            put("added", pkg)
            putJsonArray("trusted_packages") { current.sorted().forEach { add(it) } }
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(pkg in current, true)).toString()))
    },
)

fun externalAutomationRemoveTrustedPackageTool(config: ExternalAutomationConfig): Tool = Tool(
    name = "external_automation_remove_trusted_package",
    description = """
        Remove a caller package name from the trusted list. After removal, that caller will
        be rejected on subsequent intent fires. Approval-required.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("package_name", buildJsonObject { put("type", "string") })
            },
            required = listOf("package_name"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val pkg = args.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool errEnv("invalid_package_name", "package_name is required")
        if (pkg.isEmpty()) {
            return@Tool errEnv("invalid_package_name", "package_name may not be blank")
        }
        config.removeTrustedPackage(pkg)
        val current = config.trustedPackagesFlow.first()
        // Verdict from the same DataStore re-read: removed means absent.
        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
            put("removed", pkg)
            putJsonArray("trusted_packages") { current.sorted().forEach { add(it) } }
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(pkg !in current, true)).toString()))
    },
)
