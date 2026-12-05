package me.rerere.rikkahub.data.forge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.reliability.SecretRedactor

/**
 * Forge round - the drafting half of the foundry. Pure prompt-build + parse + validation;
 * the actual model call lives in [ForgeEngine] so this file stays unit-testable without
 * any Android or network surface.
 *
 * The model must answer with a single JSON object; every field is validated before a
 * proposal is built: slug rules, size caps, and a secret scan (a leaked credential must
 * never be staged into a skill, no matter which model produced it).
 */
internal data class ForgeDraft(
    val name: String,
    val title: String,
    val description: String,
    val body: String,
    val rationale: String,
    val evidence: List<String>,
    /** Tools the skill may use; the eval gate fails a case that calls anything else. */
    val allowedTools: List<String> = emptyList(),
    /** The suite the skill must pass, built from the owner's real requests. */
    val tests: List<SkillTestCase> = emptyList(),
    val version: Int = 1,
)

/**
 * The file a forge proposal stages.
 *
 * The proposal used to stage `draft.body` as SKILL.md. `SkillManager.parseSkillFile` returns null
 * for any file without YAML `name` + `description`, so every approved forge skill was invisible to
 * `listSkills()` - never shown on the Skills page, never offered to the model, never runnable. The
 * loop was a no-op that looked like a feature.
 *
 * The header is built here rather than asked of the model: the name is already validated by
 * [ForgeDraftValidation.NAME_REGEX], and a model-authored YAML block is a parsing hazard. The body
 * is kept byte-for-byte after it, so what the approval screen shows is what gets installed.
 */
internal fun forgeSkillFile(draft: ForgeDraft): String {
    // A YAML scalar cannot carry a newline, and an unquoted value containing ": " parses as a
    // nested mapping. Quote it and escape the two characters double-quoted YAML reserves.
    val description = draft.description
        .replace("\r", " ")
        .replace("\n", " ")
        .trim()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
    return buildString {
        appendLine("---")
        appendLine("name: ${draft.name}")
        appendLine("description: \"$description\"")
        // Forge skills are opt-in: an auto-loading generated skill would change every prompt.
        appendLine("auto_load: false")
        if (draft.allowedTools.isNotEmpty()) appendLine("allowed_tools: ${draft.allowedTools.joinToString(", ")}")
        appendLine("version: ${draft.version}")
        appendLine("---")
        appendLine()
        append(draft.body.trimStart())
    }
}

internal object ForgeDraftValidation {
    const val MAX_BODY_CHARS = 8_192
    const val MAX_DESCRIPTION_CHARS = 300
    const val MAX_TITLE_CHARS = 120
    const val MAX_RATIONALE_CHARS = 1_200
    val NAME_REGEX = Regex("^[a-z0-9][a-z0-9-]{2,40}$")

    /** Returns a human-readable rejection reason, or null when the draft is usable. */
    fun validate(draft: ForgeDraft, existingSkillNames: Set<String>): String? = when {
        !NAME_REGEX.matches(draft.name) ->
            "name must match ${NAME_REGEX.pattern} (got '${draft.name}')"
        draft.name in existingSkillNames ->
            "a skill named '${draft.name}' already exists"
        draft.title.isBlank() || draft.title.length > MAX_TITLE_CHARS ->
            "title must be 1..$MAX_TITLE_CHARS chars"
        draft.description.isBlank() || draft.description.length > MAX_DESCRIPTION_CHARS ->
            "description must be 1..$MAX_DESCRIPTION_CHARS chars"
        draft.body.isBlank() || draft.body.length > MAX_BODY_CHARS ->
            "body must be 1..$MAX_BODY_CHARS chars"
        draft.rationale.length > MAX_RATIONALE_CHARS ->
            "rationale exceeds $MAX_RATIONALE_CHARS chars"
        containsSecret(draft.body) || containsSecret(draft.description) ->
            "a credential-like string was found - refusing to stage it"
        else -> null
    }

    internal fun containsSecret(text: String): Boolean = SecretRedactor.redact(text) != text
}

internal object ForgeTestValidation {
    const val MIN_CASES = 2
    const val MAX_CASES = 5
    const val MAX_CASE_CHARS = 1_500
    val TOOL_NAME = Regex("^[A-Za-z0-9_.:-]{1,80}$")

    fun validate(tests: List<SkillTestCase>, allowedTools: List<String>): String? = when {
        tests.size !in MIN_CASES..MAX_CASES -> "tests must have $MIN_CASES-$MAX_CASES cases (got ${tests.size})"
        tests.any { it.input.isBlank() || it.rubric.isBlank() } -> "every test needs an input and a rubric"
        tests.any { it.input.length > MAX_CASE_CHARS || it.rubric.length > MAX_CASE_CHARS } -> "a test exceeds $MAX_CASE_CHARS chars"
        tests.any { ForgeDraftValidation.containsSecret(it.input) || ForgeDraftValidation.containsSecret(it.rubric) } ->
            "a credential-like string was found in a test - refusing to stage it"
        allowedTools.any { !TOOL_NAME.matches(it) } -> "allowed_tools has an invalid tool name"
        else -> null
    }
}

/**
 * Phase 2 - the drafting prompt from a repeated, successful procedure. The model sees the
 * owner's real requests and the tool sequence that answered them, and writes the skill AND
 * its test suite (cases built from those requests, each with a rubric).
 */
internal fun buildTrajectoryDraftPrompt(candidate: SkillCandidate, existingSkillNames: Set<String>): String = buildString {
    appendLine("You are the skill foundry of a personal Android agent. The owner keeps asking for the")
    appendLine("same kind of task, and the agent keeps solving it with the same tools. Turn that")
    appendLine("procedure into ONE reusable skill so next time it is done right in fewer steps.")
    appendLine()
    appendLine("TOOL SEQUENCE THAT WORKED: ${candidate.signature.joinToString(" -> ")}")
    appendLine("TIMES SEEN: ${candidate.count} (about ${candidate.stepsSaved} tool calls in total)")
    appendLine()
    appendLine("THE OWNER'S REQUESTS (verbatim):")
    candidate.examples.forEach { appendLine("- ${it.request.replace('\n', ' ').take(300)}") }
    if (existingSkillNames.isNotEmpty()) {
        appendLine()
        appendLine("EXISTING SKILL NAMES (do not collide): ${existingSkillNames.joinToString(", ")}")
    }
    appendLine()
    appendLine("The skill body is instructions the agent follows when it loads the skill: concrete")
    appendLine("numbered steps naming the tools, what to check, and how the result should look.")
    appendLine("allowed_tools lists every tool the steps need (the sequence above, plus any you add).")
    appendLine("tests: ${ForgeTestValidation.MIN_CASES}-${ForgeTestValidation.MAX_CASES} cases, each a request like the owner's (reuse")
    appendLine("theirs, lightly generalised) and a rubric saying what a good answer contains.")
    appendLine()
    appendLine("Answer with a SINGLE JSON object, no markdown fences, no commentary:")
    appendLine(
        """{"name":"kebab-case-slug","title":"Short title","description":"When to use it, one sentence (<=300 chars)",""" +
            """"body":"Full SKILL.md body in markdown","rationale":"Why this helps","allowed_tools":["tool_a","tool_b"],""" +
            """"tests":[{"input":"a request","rubric":"what a good answer does"}]}"""
    )
    appendLine("If this is not worth a skill, answer exactly {}.")
    append("Never include credentials or personal data beyond what the requests already say.")
}

/**
 * Phase 2 - the improvement prompt: the skill as it is, the real uses where it failed or was
 * corrected, and its suite. The patch only reaches the owner if it beats the current version.
 */
internal fun buildImprovementPrompt(skillName: String, currentBody: String, usage: SkillUsage, tests: List<SkillTestCase>): String = buildString {
    appendLine("You improve a skill of a personal Android agent. It worked in ${usage.successes} of ${usage.uses} real uses.")
    appendLine()
    appendLine("SKILL '$skillName' TODAY:")
    appendLine(currentBody.take(6000))
    appendLine()
    appendLine("REQUESTS WHERE IT FAILED OR THE OWNER HAD TO CORRECT IT:")
    usage.failures.forEach { appendLine("- ${it.request.replace('\n', ' ').take(300)} (tools: ${it.tools.joinToString(", ")})") }
    if (tests.isNotEmpty()) {
        appendLine()
        appendLine("ITS TEST SUITE:")
        tests.forEach { appendLine("- ${it.input.take(200)} => ${it.rubric.take(200)}") }
    }
    appendLine()
    appendLine("Rewrite the body so those requests would go right. Keep what already works.")
    appendLine("Add 1-2 test cases from the failed requests to the suite.")
    appendLine("Answer with a SINGLE JSON object only:")
    append("""{"body":"the full improved SKILL.md body","rationale":"what changed and why","tests":[{"input":"...","rubric":"..."}]}""")
}

/** Reads the drafted suite and tool list from the answer object. */
internal fun parseTestsAndTools(obj: kotlinx.serialization.json.JsonObject): Pair<List<SkillTestCase>, List<String>> {
    val tests = (obj["tests"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { element ->
        val case = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val input = (case["input"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val rubric = (case["rubric"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        SkillTestCase(input, rubric)
    }
    val tools = (obj["allowed_tools"] as? kotlinx.serialization.json.JsonArray).orEmpty()
        .mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    return tests to tools
}

/** The outermost JSON object of an answer; null when there is none or it is `{}`. */
internal fun answerObject(raw: String): kotlinx.serialization.json.JsonObject? {
    val trimmed = raw.trim()
    val start = trimmed.indexOf('{')
    val end = trimmed.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    val candidate = trimmed.substring(start, end + 1)
    if (candidate == "{}") return null
    return try {
        Json.parseToJsonElement(candidate) as? kotlinx.serialization.json.JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** A trajectory draft: the classic fields plus a validated suite and tool list. */
internal fun parseTrajectoryDraft(raw: String, existingSkillNames: Set<String>): Result<ForgeDraft> {
    val obj = answerObject(raw) ?: return Result.failure(IllegalArgumentException("no usable JSON object in answer"))
    fun field(name: String): String = (obj[name] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty().trim()
    val (tests, tools) = parseTestsAndTools(obj)
    val draft = ForgeDraft(
        name = field("name").lowercase(),
        title = field("title"),
        description = field("description"),
        body = field("body"),
        rationale = field("rationale"),
        evidence = emptyList(),
        allowedTools = tools,
        tests = tests,
    )
    val reason = ForgeDraftValidation.validate(draft, existingSkillNames) ?: ForgeTestValidation.validate(tests, tools)
    return if (reason == null) Result.success(draft) else Result.failure(IllegalArgumentException(reason))
}

/** An improvement answer: the new body and the suite grown by the failed requests. */
internal fun parseImprovement(raw: String, current: ForgeDraft): Result<ForgeDraft> {
    val obj = answerObject(raw) ?: return Result.failure(IllegalArgumentException("no usable JSON object in answer"))
    val body = (obj["body"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val rationale = (obj["rationale"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val (added, _) = parseTestsAndTools(obj)
    val tests = (current.tests + added.filter { it.input.isNotBlank() && it.rubric.isNotBlank() })
        .distinctBy { it.input }
        .take(ForgeTestValidation.MAX_CASES + 2)
    val patched = current.copy(body = body, rationale = rationale, tests = tests, version = current.version + 1)
    val reason = ForgeDraftValidation.validate(patched, emptySet())
        ?: if (tests.size < ForgeTestValidation.MIN_CASES) "the improved suite has too few cases" else null
    return if (reason == null) Result.success(patched) else Result.failure(IllegalArgumentException(reason))
}

/** Prompt for the drafting call; the digest is the ONLY data the model sees. */
internal fun buildForgeDraftPrompt(digest: MiningDigest, existingSkillNames: Set<String>): String = buildString {
    appendLine("You are the skill foundry of a personal Android agent. From the run-ledger digest")
    appendLine("below, design ONE new skill that would measurably help future runs.")
    appendLine()
    appendLine("A skill is a directory with a SKILL.md whose body is instructions the agent follows")
    appendLine("when the skill is invoked (1-3 paragraphs, concrete steps, tool names allowed).")
    appendLine("Prefer skills that: codify a repeated multi-step procedure, encode a recovery playbook")
    appendLine("for a recurring failure, or check a condition before a risky action.")
    appendLine()
    appendLine("DIGEST:")
    appendLine(digest.summary())
    if (digest.recentFailures.isNotEmpty()) {
        appendLine()
        appendLine("RECENT FAILURES (id | kind | error):")
        for (f in digest.recentFailures) {
            appendLine("- ${f.runId} | ${f.kind} | ${f.error}")
        }
    }
    if (existingSkillNames.isNotEmpty()) {
        appendLine()
        appendLine("EXISTING SKILL NAMES (do not collide): ${existingSkillNames.joinToString(", ")}")
    }
    appendLine()
    appendLine("Answer with a SINGLE JSON object, no markdown fences, no commentary:")
    appendLine(
        """{"name":"kebab-case-slug","title":"Short title","description":"One sentence (<=300 chars)",""" +
            """"body":"Full SKILL.md body in markdown","rationale":"Why this helps, citing the digest",""" +
            """"evidence":["<run id from the digest>"]}"""
    )
    appendLine("If the digest has nothing worth a skill, answer exactly {}.")
    append("Never include credentials or personal data in any field.")
}

/**
 * Parse the drafting answer. Tolerates code fences and surrounding prose by extracting the
 * outermost JSON object; returns null when no valid usable object is present.
 */
internal fun parseForgeDraft(raw: String, existingSkillNames: Set<String>): Result<ForgeDraft> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("empty answer"))
    val start = trimmed.indexOf('{')
    val end = trimmed.lastIndexOf('}')
    if (start < 0 || end <= start) return Result.failure(IllegalArgumentException("no JSON object in answer"))
    val candidate = trimmed.substring(start, end + 1)
    if (candidate == "{}") return Result.failure(IllegalArgumentException("model reported nothing to forge"))
    val obj = runCatching { Json.parseToJsonElement(candidate).jsonObject }
        .getOrElse { return Result.failure(IllegalArgumentException("answer is not a JSON object")) }
    fun field(name: String): String = obj[name]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    val draft = ForgeDraft(
        name = field("name").lowercase(),
        title = field("title"),
        description = field("description"),
        body = field("body"),
        rationale = field("rationale"),
        evidence = runCatching { obj["evidence"]!!.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }
            .getOrDefault(emptyList()),
    )
    val reason = ForgeDraftValidation.validate(draft, existingSkillNames)
    return if (reason == null) Result.success(draft) else Result.failure(IllegalArgumentException(reason))
}
