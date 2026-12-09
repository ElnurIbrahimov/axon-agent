package me.rerere.rikkahub.data.forge

import me.rerere.rikkahub.data.usage.generateBackgroundText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.skills.SkillTestRunner

/** One case a skill must pass: a realistic request and what a good answer does. */
@Serializable
data class SkillTestCase(
    val input: String,
    val rubric: String,
)

/** How one case went. */
@Serializable
data class CaseResult(
    val input: String,
    val rubric: String,
    /** 0-10 from the judge; 0 when the run itself failed. */
    val score: Double,
    val passed: Boolean,
    val reason: String,
    val toolsUsed: List<String> = emptyList(),
    /** Tools the run called that the skill did not declare. Any here fails the case. */
    val outOfScope: List<String> = emptyList(),
)

/** A skill's results on its whole suite. */
@Serializable
data class Scorecard(
    val cases: List<CaseResult>,
    val evaluatedAtMs: Long = 0L,
) {
    val passed: Int get() = cases.count { it.passed }
    val total: Int get() = cases.size
    /** Mean judge score, 0-10. */
    val meanScore: Double get() = if (cases.isEmpty()) 0.0 else cases.sumOf { it.score } / cases.size
    val label: String get() = "$passed/$total"

    /** True when this card is strictly better than [other]: more passes, or as many and a higher mean. */
    fun beats(other: Scorecard): Boolean =
        passed > other.passed || (passed == other.passed && meanScore > other.meanScore + 0.5)
}

/** A case passes at 7/10 or better from the judge with no out-of-scope tool. */
internal const val PASS_SCORE = 7.0

/**
 * The declared-scope check. Meta tools (loading the skill itself, searching tools, asking the
 * owner) are always allowed; an empty declaration means no limit.
 */
internal fun outOfScopeTools(used: List<String>, allowed: List<String>): List<String> {
    if (allowed.isEmpty()) return emptyList()
    val ok = allowed.toSet() + META_TOOLS
    return used.filter { it !in ok }.distinct()
}

internal fun buildJudgePrompt(case: SkillTestCase, answer: String, toolsUsed: List<String>): String = buildString {
    appendLine("You grade one test of an AI agent's skill. Be strict and concrete.")
    appendLine()
    appendLine("REQUEST:")
    appendLine(case.input.take(1500))
    appendLine()
    appendLine("RUBRIC (what a good answer does):")
    appendLine(case.rubric.take(1500))
    appendLine()
    appendLine("TOOLS THE AGENT CALLED: ${toolsUsed.joinToString(", ").ifBlank { "none" }}")
    appendLine()
    appendLine("AGENT'S FINAL ANSWER:")
    appendLine(answer.take(6000))
    appendLine()
    appendLine("Score 0-10 against the rubric (10 = fully meets it, 7 = acceptable, below 7 = not good enough).")
    append("""Answer with a single JSON object only: {"score": <0-10>, "reason": "<one sentence>"}""")
}

/** The judge's score and reason; null when the answer has no usable JSON. */
internal fun parseJudge(raw: String): Pair<Double, String>? {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    val obj = try {
        Json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: return null
    val score = (obj["score"] as? JsonPrimitive)?.doubleOrNull ?: return null
    val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    return score.coerceIn(0.0, 10.0) to reason.take(300)
}

/**
 * Runs a skill's suite: each case in a scratch headless chat with the skill's body applied,
 * then the fast model grades the answer against the case's rubric. A case that used a tool
 * outside the skill's declared list fails whatever its score.
 */
class SkillEvaluator(
    private val runnerFor: (body: String) -> SkillTestRunner,
    private val judge: suspend (prompt: String) -> String?,
) {
    suspend fun evaluate(
        skillName: String,
        body: String,
        allowedTools: List<String>,
        cases: List<SkillTestCase>,
    ): Scorecard {
        val results = cases.map { case -> runCase(skillName, body, allowedTools, case) }
        return Scorecard(results, System.currentTimeMillis())
    }

    private suspend fun runCase(skillName: String, body: String, allowedTools: List<String>, case: SkillTestCase): CaseResult {
        val terminal = try {
            runnerFor(body).runOnce(skillName, case.input).last()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SkillTestRunner.TestRunState.Error("harness_failed", e.message)
        }
        if (terminal !is SkillTestRunner.TestRunState.Done) {
            val why = (terminal as? SkillTestRunner.TestRunState.Error)?.let { "${it.error}: ${it.detail.orEmpty()}" } ?: "no result"
            return CaseResult(case.input, case.rubric, 0.0, false, why.take(300))
        }
        val outOfScope = outOfScopeTools(terminal.toolNames, allowedTools)
        val verdict = judge(buildJudgePrompt(case, terminal.text, terminal.toolNames))?.let(::parseJudge)
            ?: return CaseResult(case.input, case.rubric, 0.0, false, "the judge gave no usable score", terminal.toolNames, outOfScope)
        val (score, reason) = verdict
        val passed = score >= PASS_SCORE && outOfScope.isEmpty()
        val why = if (outOfScope.isNotEmpty()) "used undeclared tools: ${outOfScope.joinToString(", ")}. $reason" else reason
        return CaseResult(case.input, case.rubric, score, passed, why.take(300), terminal.toolNames, outOfScope)
    }

    companion object {
        /**
         * The fast model (else the chat model) as the judge, the way reflection calls it. [source]
         * is what the background-cost ledger books the call under ("forecast", "miss_digest"...).
         */
        fun judgeWith(
            settingsStore: SettingsStore,
            providerManager: ProviderManager,
            source: String = "judge",
        ): suspend (String) -> String? = { prompt ->
            withTimeoutOrNull(60_000) {
                try {
                    // The workers that call this run in a cold process: settingsFlow starts as the
                    // placeholder, so read the store itself and give up only if it is unreadable.
                    val settings = settingsStore.settingsFlowRaw.first().takeUnless { it.init }
                        ?: return@withTimeoutOrNull null
                    // The chat model stands in only off the phone: an on-device engine holds the chat.
                    val model = settings.findModelById(settings.fastModelId)
                        ?: settings.getCurrentChatModel()?.takeUnless { it.isOnDevice(settings) }
                    val provider = model?.findProvider(settings.providers)
                    if (model == null || provider == null || !provider.enabled) {
                        null
                    } else {
                        providerManager.getProviderByType(provider).generateBackgroundText(
                            source = source,
                            providerSetting = provider,
                            messages = listOf(UIMessage.user(prompt)),
                            params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
                        ).message.toText()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("SkillEvaluator", "judge call failed", e)
                    null
                }
            }
        }
    }
}

private val testsJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

/** The suite file a forged skill carries next to SKILL.md. */
const val SKILL_TESTS_FILE = "tests.json"

fun encodeTests(cases: List<SkillTestCase>): String = testsJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(SkillTestCase.serializer()), cases)

fun decodeTests(text: String): List<SkillTestCase> = try {
    testsJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(SkillTestCase.serializer()), text)
} catch (_: IllegalArgumentException) {
    emptyList()
}
