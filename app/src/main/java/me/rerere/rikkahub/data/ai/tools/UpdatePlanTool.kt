package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.PlanStatus

internal const val UPDATE_PLAN_TOOL_NAME = "update_plan"

private const val MAX_PLAN_STEPS = 12
private const val MAX_STEP_CHARS = 200

/**
 * The model's own task list. The plan card shows the latest call's steps and statuses, so the
 * progress you see is what the model says it has done, not a guess. Its arguments are the
 * plan; nothing is stored anywhere else, so the plan survives resume, failover and compaction
 * with the conversation itself.
 */
internal fun updatePlanTool(): Tool = Tool(
    name = "update_plan",
    parallelSafe = true,
    description = """
        Keep a short task list for a job that takes several steps (3 or more actions). Send the
        whole list each time, with each step's status: pending, in_progress, done or failed.
        Call it once you know the steps, then again when a step finishes or the plan changes -
        in the same reply as your next action, not as a step of its own. Skip it for simple
        questions. The user sees this list as your progress.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("plan", buildJsonObject {
                    put("type", "array")
                    put("description", "Every step, in order (at most $MAX_PLAN_STEPS).")
                    put("items", buildJsonObject {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("step") {
                                put("type", "string")
                                put("description", "What this step does, in a few words.")
                            }
                            putJsonObject("status") {
                                put("type", "string")
                                putJsonArray("enum") {
                                    add("pending"); add("in_progress"); add("done"); add("failed")
                                }
                            }
                        }
                        putJsonArray("required") { add("step"); add("status") }
                    })
                })
                putJsonObject("note") {
                    put("type", "string")
                    put("description", "Optional: why the plan changed.")
                }
            },
            required = listOf("plan"),
        )
    },
    execute = { args ->
        val plan = parseUpdatePlan(args)
        val text = if (plan == null) {
            buildJsonObject {
                put("error", "invalid_plan")
                put("detail", "plan must be a list of {step, status} with 1-$MAX_PLAN_STEPS steps; status is pending, in_progress, done or failed")
            }.toString()
        } else {
            val done = plan.statuses.count { it == PlanStatus.DONE }
            val current = plan.steps.withIndex().firstOrNull { plan.statuses[it.index] == PlanStatus.RUNNING }?.value
            "Plan updated: $done/${plan.steps.size} done" + (current?.let { ". Now: $it" } ?: "")
        }
        listOf(UIMessagePart.Text(text))
    },
)

/** The plan in update_plan [args], or null when they are not a usable plan. */
internal fun parseUpdatePlan(args: JsonElement?): UIMessageAnnotation.Plan? {
    val items = ((args as? JsonObject)?.get("plan") as? JsonArray) ?: return null
    if (items.isEmpty() || items.size > MAX_PLAN_STEPS) return null
    val steps = mutableListOf<String>()
    val statuses = mutableListOf<String>()
    for (item in items) {
        val obj = item as? JsonObject ?: return null
        val step = (obj["step"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val status = when ((obj["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
            "pending", "todo", null -> PlanStatus.PENDING
            "in_progress", "in-progress", "running", "active" -> PlanStatus.RUNNING
            "done", "completed", "complete" -> PlanStatus.DONE
            "failed", "blocked", "skipped" -> PlanStatus.FAILED
            else -> return null
        }
        steps += step.take(MAX_STEP_CHARS)
        statuses += status
    }
    return UIMessageAnnotation.Plan(steps = steps, statuses = statuses)
}
