package me.rerere.rikkahub.workflow.record

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition

/**
 * SOTA plan 5.3 - compiles recorded events into workflow actions. Semantic selectors are
 * preferred (click_node / set_text by text or resource id) because they survive layout
 * changes; records without a selector are skipped, not coordinate-guessed.
 */
object RecordedWorkflowCompiler {

    const val MAX_ACTIONS = 80

    /** Pauses shorter than this are hand jitter, not intent. */
    const val GAP_WAIT_THRESHOLD_MS = 1_500L

    /** A synthesized wait never exceeds this many seconds. */
    const val GAP_WAIT_CAP_SECONDS = 20f

    /** How long a replayed tap or entry waits for its app and element (a slow app, a page still loading). */
    const val FIND_WAIT_MS = 5_000

    data class CompileResult(
        val definition: WorkflowDefinition?,
        val actionCount: Int,
        val skipped: Int,
    )

    /** System packages whose state changes are noise, not user intent. */
    private val SYSTEM_PACKAGE_PREFIXES = listOf("com.android.systemui", "android", "com.android.settings.intelligence")

    fun compile(
        events: List<ScreenRecorder.RecordedEvent>,
        name: String,
        authoringAssistantId: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): CompileResult {
        val actions = mutableListOf<WorkflowAction>()
        var skipped = 0
        var lastForeground: String? = null
        // Recorded pauses become wait actions: the demo's rhythm is the
        // timing the user means. Gaps under [GAP_WAIT_THRESHOLD_MS] are noise; each
        // synthesized wait caps at [GAP_WAIT_CAP_SECONDS] so a coffee break mid-recording
        // does not bake a stall into the workflow.
        var lastEventAtMs: Long? = null

        for (event in events) {
            val action: WorkflowAction? = when (event.kind) {
                ScreenRecorder.KIND_FOREGROUND -> {
                    val pkg = event.packageName
                    if (pkg.isNullOrBlank() ||
                        pkg == lastForeground ||
                        SYSTEM_PACKAGE_PREFIXES.any { pkg.startsWith(it) }
                    ) {
                        skipped++
                        null
                    } else {
                        lastForeground = pkg
                        WorkflowAction(
                            tool = "launch_app",
                            args = buildJsonObject { put("package_name", pkg) },
                            timeoutSeconds = 30,
                        )
                    }
                }

                ScreenRecorder.KIND_CLICK -> {
                    val by = event.by
                    val value = event.value
                    if (by.isNullOrBlank() || value.isNullOrBlank()) {
                        skipped++
                        null
                    } else {
                        WorkflowAction(
                            tool = "click_node",
                            args = buildJsonObject {
                                put("by", by)
                                put("value", value)
                                // P3 - the other ways to find it when the label moves or changes.
                                event.locator?.let { put("locator", it.toJson()) }
                                // Replay presses it only in the app it was pressed in, once it is there.
                                event.packageName?.takeIf { it.isNotBlank() }?.let { put("package_name", it) }
                                put("wait_ms", FIND_WAIT_MS)
                            },
                            timeoutSeconds = 30,
                        )
                    }
                }

                ScreenRecorder.KIND_TEXT -> {
                    val by = event.by
                    val value = event.value
                    val text = event.text
                    if (by.isNullOrBlank() || value.isNullOrBlank() || text.isNullOrBlank()) {
                        skipped++
                        null
                    } else {
                        WorkflowAction(
                            tool = "set_text",
                            args = buildJsonObject {
                                put("by", by)
                                put("value", value)
                                put("text", text)
                                event.packageName?.takeIf { it.isNotBlank() }?.let { put("package_name", it) }
                                put("wait_ms", FIND_WAIT_MS)
                            },
                            timeoutSeconds = 30,
                        )
                    }
                }

                ScreenRecorder.KIND_SCROLL -> {
                    val direction = event.direction
                    if (direction.isNullOrBlank()) {
                        skipped++
                        null
                    } else {
                        WorkflowAction(
                            tool = "scroll",
                            args = buildJsonObject { put("direction", direction) },
                            timeoutSeconds = 30,
                        )
                    }
                }

                else -> {
                    skipped++
                    null
                }
            }
            if (action == null) continue
            val gapMs = lastEventAtMs?.let { event.atMs - it } ?: 0L
            lastEventAtMs = event.atMs
            if (gapMs >= GAP_WAIT_THRESHOLD_MS &&
                actions.lastOrNull()?.tool != me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
            ) {
                if (actions.size < MAX_ACTIONS) {
                    actions += WorkflowAction(
                        tool = me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL,
                        args = buildJsonObject {
                            put("seconds", (gapMs / 1000f).coerceAtMost(GAP_WAIT_CAP_SECONDS))
                        },
                        timeoutSeconds = 30,
                    )
                } else {
                    skipped++
                }
            }
            val previous = actions.lastOrNull()
            // Repeated scrolls are kept: five flings to reach an item replay as five, not one.
            if (previous != null && previous.tool == action.tool && previous.args == action.args && action.tool != "scroll") {
                skipped++
                continue
            }
            if (actions.size >= MAX_ACTIONS) {
                skipped++
                continue
            }
            actions += action
        }

        if (actions.isEmpty()) return CompileResult(null, 0, skipped)
        val definition = WorkflowDefinition(
            id = kotlin.uuid.Uuid.random().toString(),
            name = name,
            description = null,
            enabled = true,
            trigger = TriggerSpec.Manual,
            conditions = emptyList(),
            actions = actions,
            cooldownSeconds = 0,
            maxRunsPerDay = null,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            authoringAssistantId = authoringAssistantId,
            // The user is saving exactly these actions; that approval is
            // what lets the four recorded tool kinds run unattended. The hash binds the grant to
            // this list, so any later edit invalidates it.
            recordedGrant = me.rerere.rikkahub.workflow.model.RecordedGrant(
                tools = actions.map { it.tool }.distinct(),
                actionsHash = me.rerere.rikkahub.workflow.model.recordedActionsHash(actions),
            ),
        )
        return CompileResult(definition, actions.size, skipped)
    }
}
