package me.rerere.rikkahub.data.ai.research

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Research upgrade R3.3 - a deep run shows its plan before it starts: the sub-questions it will
 * look into and up to three questions for the user (scope, region, time frame...). The user can
 * edit the plan and answer, start it, or just go; whatever they give rides with the question as
 * the run's notes.
 */
@Serializable
data class ResearchPlanPreview(
    val subQuestions: List<String>,
    val questions: List<String> = emptyList(),
)

internal const val PLAN_MAX_SUB_QUESTIONS = 6
internal const val PLAN_MAX_QUESTIONS = 3

internal fun planPreviewPrompt(question: String): String = """
    You are drafting the plan of a deep web research run, to show the user before it starts.
    Question: ${promptLine(question)}

    Respond with JSON only: {"sub_questions": ["..."], "questions": ["..."]}
    - "sub_questions": 3 to $PLAN_MAX_SUB_QUESTIONS focused sub-questions that together answer the question,
      written in the question's language.
    - "questions": at most $PLAN_MAX_QUESTIONS short questions for the user, only where the answer would change
      what gets researched (scope, region, time frame, purpose). Use [] when the question is clear.
""".trimIndent()

private val planJson = Json { ignoreUnknownKeys = true; isLenient = true }
// Both braces escaped: Android's regex engine rejects a bare `}` (desktop Java does not).
private val JSON_OBJECT = Regex("""\{[\s\S]*\}""")

internal fun parsePlanPreview(raw: String?): ResearchPlanPreview? {
    val body = raw?.let { JSON_OBJECT.find(it)?.value } ?: return null
    val obj = runCatching { planJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
    fun strings(key: String, limit: Int) = (obj[key] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        .distinct()
        .take(limit)
    val subQuestions = strings("sub_questions", PLAN_MAX_SUB_QUESTIONS)
    if (subQuestions.isEmpty()) return null
    return ResearchPlanPreview(subQuestions, strings("questions", PLAN_MAX_QUESTIONS))
}

/**
 * The notes a started plan hands the run: the sub-questions when the user changed them, and each
 * answered question. Null when there is nothing beyond the plan as drafted.
 */
internal fun planNotes(plan: ResearchPlanPreview, subQuestions: List<String>, answers: List<String>): String? {
    val edited = subQuestions.map(String::trim).filter(String::isNotEmpty)
    return buildString {
        if (edited.isNotEmpty() && edited != plan.subQuestions) {
            appendLine("Cover these sub-questions:")
            edited.forEach { appendLine("- $it") }
        }
        plan.questions.zip(answers).forEach { (question, answer) ->
            if (answer.isNotBlank()) appendLine("$question ${answer.trim()}")
        }
    }.trim().takeIf { it.isNotEmpty() }
}
