package me.rerere.rikkahub.workflow.execution

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/*
 * Phase 3 - the data a run carries between steps. A step with an `id` stores its output under
 * `steps.<id>`; the trigger's details sit under `trigger`; a for-each step sees the current
 * element as `item`. Any string in a step's args may say `{{steps.price.value}}`. Pure: no IO.
 */

/** Model-step and run-workflow primitives, like `wait`: handled by the runner, not the registry. */
const val MODEL_STEP_TOOL = "model"
const val RUN_WORKFLOW_STEP_TOOL = "run_workflow"

private val TEMPLATE = Regex("""\{\{\s*([A-Za-z0-9_.\-\[\]]+)\s*\}\}""")

/** The value at a dotted [path] (`steps.fetch.items.0.title`) in [context]; null when absent. */
fun resolvePath(context: JsonObject, path: String): JsonElement? {
    var node: JsonElement? = context
    for (part in path.split('.').filter { it.isNotEmpty() }) {
        node = when (val current = node) {
            is JsonObject -> current[part]
            is JsonArray -> part.toIntOrNull()?.let { current.getOrNull(it) }
            else -> null
        } ?: return null
    }
    return node
}

/** A value as text the way it reads inside a sentence (no quotes around strings). */
fun asText(element: JsonElement?): String = when (element) {
    null, JsonNull -> ""
    is JsonPrimitive -> element.contentOrNull.orEmpty()
    else -> element.toString()
}

/**
 * Fills `{{path}}` placeholders in [value]. A string that is exactly one placeholder takes
 * the referenced value's own type (a number stays a number, a list a list); mixed text gets
 * the values written in. Unknown paths become empty.
 */
fun fillTemplates(value: JsonElement, context: JsonObject): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.mapValues { (_, v) -> fillTemplates(v, context) })
    is JsonArray -> JsonArray(value.map { fillTemplates(it, context) })
    is JsonPrimitive -> if (!value.isString) value else fillString(value.content, context)
    else -> value
}

private fun fillString(text: String, context: JsonObject): JsonElement {
    val whole = TEMPLATE.matchEntire(text.trim())
    if (whole != null) return resolvePath(context, whole.groupValues[1]) ?: JsonPrimitive("")
    if (!text.contains("{{")) return JsonPrimitive(text)
    return JsonPrimitive(TEMPLATE.replace(text) { asText(resolvePath(context, it.groupValues[1])) })
}

/** Tools whose `url` argument opens or reads a web address. */
private val URL_TOOLS = me.rerere.rikkahub.data.ai.tools.OutwardActions.URL_OPENERS +
    me.rerere.rikkahub.data.ai.tools.OutwardActions.WEB_GETS

/**
 * A step's args with `{{...}}` filled in for [tool]. In the `url` of a tool that opens or reads a
 * web address, a trigger value (outside text: a notification, a calendar title, a network name) is
 * percent-encoded wherever it lands, so it can fill a query but never choose the address. Every
 * other argument, and the step's own data, is filled as plain text.
 */
fun fillStepArgs(tool: String, args: JsonObject, context: JsonObject): JsonObject {
    val filled = fillTemplates(args, context) as? JsonObject ?: args
    val url = (args["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (tool !in URL_TOOLS || url == null || TEMPLATE.findAll(url).none { isTriggerPath(it.groupValues[1]) }) return filled
    val encoded = TEMPLATE.replace(url) { match ->
        val path = match.groupValues[1]
        val value = asText(resolvePath(context, path))
        if (isTriggerPath(path)) java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20") else value
    }
    return JsonObject(filled + ("url" to JsonPrimitive(encoded)))
}

private fun isTriggerPath(path: String): Boolean = path == "trigger" || path.startsWith("trigger.")

/** A template-filled string (for prompts and conditions). */
fun fillText(text: String, context: JsonObject): String = asText(fillString(text, context)).ifEmpty {
    if (TEMPLATE.matchEntire(text.trim()) != null) "" else text
}

private val OPERATORS = listOf("!contains", "contains", "==", "!=", "<=", ">=", "<", ">")

/**
 * A step's `when`: `{{steps.price.value}} < 100`, `{{steps.check.changed}} == true`,
 * `{{trigger.title}} contains invoice`, or a lone value (true unless empty, "false", "0",
 * "no" or "null"). Clauses join with `&&` or `||`, read left to right.
 */
fun evaluateCondition(expression: String, context: JsonObject): Boolean {
    val orParts = expression.split("||")
    return orParts.any { part -> part.split("&&").all { clause -> evaluateClause(clause.trim(), context) } }
}

private fun evaluateClause(clause: String, context: JsonObject): Boolean {
    if (clause.isEmpty()) return true
    val op = OPERATORS.firstNotNullOfOrNull { candidate ->
        val at = findOperator(clause, candidate)
        if (at >= 0) candidate to at else null
    }
    if (op == null) return truthy(operand(clause, context))
    val (symbol, at) = op
    val left = operand(clause.substring(0, at).trim(), context)
    val right = operand(clause.substring(at + symbol.length).trim(), context)
    val leftNum = left.toDoubleOrNull()
    val rightNum = right.toDoubleOrNull()
    return when (symbol) {
        "contains" -> left.contains(right, ignoreCase = true)
        "!contains" -> !left.contains(right, ignoreCase = true)
        "==" -> if (leftNum != null && rightNum != null) leftNum == rightNum else left.equals(right, ignoreCase = true)
        "!=" -> if (leftNum != null && rightNum != null) leftNum != rightNum else !left.equals(right, ignoreCase = true)
        else -> {
            if (leftNum == null || rightNum == null) return false
            when (symbol) {
                "<" -> leftNum < rightNum
                "<=" -> leftNum <= rightNum
                ">" -> leftNum > rightNum
                else -> leftNum >= rightNum
            }
        }
    }
}

/** Where [operator] sits outside any `{{...}}`; word operators need spaces around them. */
private fun findOperator(clause: String, operator: String): Int {
    var depth = 0
    var i = 0
    while (i < clause.length) {
        if (clause.startsWith("{{", i)) { depth++; i += 2; continue }
        if (clause.startsWith("}}", i)) { depth = (depth - 1).coerceAtLeast(0); i += 2; continue }
        if (depth == 0 && clause.startsWith(operator, i)) {
            val word = operator.first().isLetter() || operator.startsWith("!c")
            if (!word || ((i == 0 || clause[i - 1] == ' ') && clause.getOrNull(i + operator.length) == ' ')) return i
        }
        i++
    }
    return -1
}

private fun operand(raw: String, context: JsonObject): String {
    val text = raw.trim()
    val unquoted = if (text.length >= 2 && (text.startsWith('"') && text.endsWith('"') || text.startsWith('\'') && text.endsWith('\''))) {
        text.substring(1, text.length - 1)
    } else text
    return fillText(unquoted, context).trim()
}

private fun truthy(value: String): Boolean =
    value.isNotEmpty() && value.lowercase() !in setOf("false", "0", "no", "null", "[]", "{}")

private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * A step's output as data: a JSON object answer stays an object, a list becomes
 * `{"items": [...]}`, anything else `{"text": "..."}`. The text is always under `text` too
 * when the answer was not JSON.
 */
fun stepOutput(text: String): JsonObject {
    val trimmed = text.trim()
    val parsed = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        try {
            lenientJson.parseToJsonElement(trimmed)
        } catch (_: IllegalArgumentException) {
            null
        }
    } else null
    return when (parsed) {
        is JsonObject -> parsed
        is JsonArray -> buildJsonObject { put("items", parsed); put("text", JsonPrimitive(trimmed)) }
        else -> buildJsonObject { put("text", JsonPrimitive(trimmed)) }
    }
}

/** The JSON object inside a model's answer (fences and prose around it are dropped). */
fun modelOutput(answer: String): JsonObject {
    val start = answer.indexOf('{')
    val end = answer.lastIndexOf('}')
    if (start in 0 until end) {
        val obj = try {
            lenientJson.parseToJsonElement(answer.substring(start, end + 1)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        if (obj != null) return obj
    }
    return buildJsonObject { put("text", JsonPrimitive(answer.trim())) }
}

/** The run's data with [output] stored under `steps.<id>`. */
fun withStepOutput(context: JsonObject, id: String, output: JsonElement): JsonObject {
    val steps = (context["steps"] as? JsonObject).orEmpty() + (id to output)
    return JsonObject(context + ("steps" to JsonObject(steps)))
}

/**
 * The context a run starts from: the trigger's details and nothing else yet. Each text in them is
 * outside text with no length limit of its own (a notification title), so it is cut first.
 */
fun runContext(trigger: JsonObject = JsonObject(emptyMap())): JsonObject =
    JsonObject(mapOf("trigger" to capTriggerValues(trigger), "steps" to JsonObject(emptyMap())))

/** How long one trigger text may be before it reaches a step. */
const val TRIGGER_VALUE_MAX_CHARS = 1000

/** [element] with every text in it cut at [TRIGGER_VALUE_MAX_CHARS], a cut one ending with "…". */
fun capTriggerValues(element: JsonObject): JsonObject = capValue(element) as JsonObject

private fun capValue(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { (_, v) -> capValue(v) })
    is JsonArray -> JsonArray(element.map { capValue(it) })
    is JsonPrimitive -> {
        val text = element.content
        if (!element.isString || text.length <= TRIGGER_VALUE_MAX_CHARS) element
        else {
            var end = TRIGGER_VALUE_MAX_CHARS - 1
            if (Character.isHighSurrogate(text[end - 1])) end--
            JsonPrimitive(text.substring(0, end) + "…")
        }
    }
}

/** One line of a run's timeline. */
@Serializable
data class StepRecord(
    val index: Int,
    val tool: String,
    val id: String? = null,
    /** ok, skipped, failed, stubbed (dry run) or continued (failed with on_error=continue). */
    val status: String,
    val detail: String = "",
    val ms: Long = 0L,
)
