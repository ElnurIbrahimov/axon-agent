package me.rerere.rikkahub.data.forge

import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.skills.SkillTestRunner
import me.rerere.rikkahub.data.agentrun.AgentRunRepository

/**
 * The skill foundry. One pass, in order of value:
 *  1. **Improve**: a forged skill that keeps failing or getting corrected in real use gets a
 *     patch drafted from those uses; it is offered only if it beats the installed version on
 *     the skill's suite.
 *  2. **Learn**: a procedure the owner repeated successfully (same tools, similar requests,
 *     3+ times) becomes a new skill drafted with a test suite from those requests, then run
 *     through the eval gate.
 *  3. **Recover** (the original path): a recurring failure in the run ledger.
 * Up to [MAX_PENDING] proposals wait for review at once. Nothing is installed here; approval
 * happens from the Skills page via [ForgeApplier]. A pass runs at most once at a time.
 */
class ForgeEngine(
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val skillManager: SkillManager,
    private val agentRunRepo: AgentRunRepository,
    private val providerManager: ProviderManager,
) {

    sealed class Outcome {
        data class Proposed(val skillName: String, val testPassed: Boolean) : Outcome()
        data class NothingToForge(val reason: String) : Outcome()
        data class Rejected(val reason: String) : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    private val evaluator by lazy {
        SkillEvaluator(
            runnerFor = { body ->
                SkillTestRunner(
                    driver = SkillTestRunner.defaultDriver(chatService, conversationRepo, settingsStore),
                    skillBodyReader = { body },
                    timeoutMs = TEST_TIMEOUT_MS,
                )
            },
            judge = SkillEvaluator.judgeWith(settingsStore, providerManager),
        )
    }

    suspend fun runOnce(filesRoot: File): Outcome = runMutex.withLock {
        val pending = ForgeStore.listPending(filesRoot)
        if (pending.size >= MAX_PENDING) {
            return@withLock Outcome.NothingToForge("${pending.size} proposals awaiting review")
        }
        val existingNames = skillManager.listSkills().map { it.name }.toSet() + pending.map { it.skillName }
        val turns = recentTurns()

        improveOnce(filesRoot, turns, pending)?.let { return@withLock it }
        learnOnce(filesRoot, turns, pending, existingNames)?.let { return@withLock it }
        recoverOnce(filesRoot, existingNames)
    }

    /** The turns of the last [MINING_WINDOW_DAYS] days. */
    private suspend fun recentTurns(): List<TurnView> {
        val since = System.currentTimeMillis() - MINING_WINDOW_DAYS * 24L * 60L * 60L * 1000L
        // The owner's own chats only, as the Journal reads them: incognito chats and machine-made
        // ones (scheduled jobs, sub-agents, external automations, drafts) were mined too, and a
        // drafted skill could quote them.
        return conversationRepo.getRecentConversationsAll(CONVERSATION_LIMIT, ownOnly = true)
            .flatMap(::turnsOf)
            .filter { it.atMs >= since }
    }

    private suspend fun improveOnce(filesRoot: File, turns: List<TurnView>, pending: List<ForgeProposal>): Outcome? {
        val usage = skillUsage(turns)
        val forged = skillManager.listSkills().filter { File(it.skillDir, ForgeApplier.FORGE_META_FILE).isFile }
        val (skill, use) = forged
            .mapNotNull { skill -> usage[skill.name]?.let { skill to it } }
            .filter { (skill, use) ->
                use.uses >= MIN_USES_TO_IMPROVE && use.successRate < IMPROVE_BELOW && pending.none { it.skillName == skill.name }
            }
            .minByOrNull { (_, use) -> use.successRate }
            ?: return null
        val skillMd = skill.skillFile.takeIf { it.isFile }?.readText() ?: return null
        val body = skillManager.readSkillBody(skill.name) ?: return null
        val tests = File(skill.skillDir, SKILL_TESTS_FILE).takeIf { it.isFile }?.readText()?.let(::decodeTests).orEmpty()
        val current = ForgeDraft(
            name = skill.name,
            title = skill.name,
            description = skill.description,
            body = body,
            rationale = "",
            evidence = emptyList(),
            allowedTools = allowedToolsOf(skillMd),
            tests = tests,
            version = ForgeVersions.currentVersion(skillManager, skill.name),
        )
        val answer = draftViaConversation(buildImprovementPrompt(skill.name, body, use, tests)) ?: return null
        val patched = parseImprovement(answer, current).getOrElse { return Outcome.Rejected(it.message ?: "improvement rejected") }
        // Both versions sit the same (grown) suite; only a strictly better patch is offered.
        val baseline = evaluator.evaluate(skill.name, current.body, current.allowedTools, patched.tests)
        val card = evaluator.evaluate(skill.name, patched.body, patched.allowedTools, patched.tests)
        if (!card.beats(baseline)) {
            return Outcome.NothingToForge("improving ${skill.name} did not beat ${baseline.label} (got ${card.label})")
        }
        val proposal = ForgeProposal(
            id = Uuid.random().toString(),
            createdAtMs = System.currentTimeMillis(),
            title = skill.name,
            skillName = skill.name,
            description = skill.description,
            rationale = patched.rationale,
            digestSummary = "worked in ${use.successes} of ${use.uses} uses",
            modelId = currentModelId(),
            testPassed = card.passed == card.total,
            testNotes = "${baseline.label} -> ${card.label}",
            kind = ForgeProposal.KIND_IMPROVE,
            scorecard = card,
            baseline = baseline,
            priority = IMPROVE_PRIORITY,
            version = patched.version,
        )
        return stage(filesRoot, proposal, patched)
    }

    private suspend fun learnOnce(
        filesRoot: File,
        turns: List<TurnView>,
        pending: List<ForgeProposal>,
        existingNames: Set<String>,
    ): Outcome? {
        val seen = (pending + ForgeStore.history(filesRoot)).map { it.signature }.filter { it.isNotEmpty() }.toSet()
        val candidate = mineTrajectories(turns).firstOrNull { it.signature !in seen } ?: return null
        val answer = draftViaConversation(buildTrajectoryDraftPrompt(candidate, existingNames))
            ?: return Outcome.Failed("drafting conversation did not finish")
        val draft = parseTrajectoryDraft(answer, existingNames).getOrElse {
            return Outcome.Rejected(it.message ?: "draft rejected")
        }
        val card = evaluator.evaluate(draft.name, draft.body, draft.allowedTools, draft.tests)
        val proposal = ForgeProposal(
            id = Uuid.random().toString(),
            createdAtMs = System.currentTimeMillis(),
            title = draft.title,
            skillName = draft.name,
            description = draft.description,
            rationale = draft.rationale,
            digestSummary = "seen ${candidate.count} times: ${candidate.signature.joinToString(" -> ")}",
            modelId = currentModelId(),
            testPassed = card.passed == card.total,
            testNotes = card.label,
            scorecard = card,
            priority = candidate.stepsSaved,
            signature = candidate.signature,
        )
        return stage(filesRoot, proposal, draft)
    }

    /** The original ledger-failure path, used when nothing better is found. */
    private suspend fun recoverOnce(filesRoot: File, existingNames: Set<String>): Outcome {
        val now = System.currentTimeMillis()
        val windowMs = MINING_WINDOW_DAYS * 24L * 60L * 60L * 1000L
        val runs = agentRunRepo.getRecent(MINING_LIMIT).filter { it.createdAtMs >= now - windowMs }
        val digest = mineRuns(runs, windowDays = MINING_WINDOW_DAYS)
        if (digest.runCount < MIN_RUNS_TO_FORGE) {
            return Outcome.NothingToForge("no repeated task to learn from yet, and only ${digest.runCount} runs in the ledger")
        }
        val answer = draftViaConversation(buildForgeDraftPrompt(digest, existingNames))
            ?: return Outcome.Failed("drafting conversation did not finish")
        val draft = parseForgeDraft(answer, existingNames).getOrElse {
            return Outcome.Rejected(it.message ?: "draft rejected")
        }
        val test = testDraft(draft)
        val proposal = ForgeProposal(
            id = Uuid.random().toString(),
            createdAtMs = now,
            title = draft.title,
            skillName = draft.name,
            description = draft.description,
            rationale = draft.rationale,
            evidenceRunIds = draft.evidence.filter { id -> digest.recentFailures.any { it.runId == id } },
            digestSummary = digest.summary(),
            modelId = currentModelId(),
            testPassed = test.passed,
            testNotes = test.notes,
        )
        return stage(filesRoot, proposal, draft)
    }

    private fun stage(filesRoot: File, proposal: ForgeProposal, draft: ForgeDraft): Outcome {
        val files = buildMap {
            // A SKILL.md without YAML name+description is rejected by
            // SkillManager, so staging the bare body made every approved skill invisible.
            put("SKILL.md", forgeSkillFile(draft))
            if (draft.tests.isNotEmpty()) put(SKILL_TESTS_FILE, encodeTests(draft.tests))
        }
        if (!ForgeStore.saveProposal(filesRoot = filesRoot, proposal = proposal, skillFiles = files)) {
            return Outcome.Failed("could not stage the proposal")
        }
        return Outcome.Proposed(skillName = proposal.skillName, testPassed = proposal.testPassed == true)
    }

    /**
     * The eval gate for any installed skill (imported, hand-written or forged): drafts a suite
     * from the skill itself when it has none, runs it, and keeps the scorecard next to it.
     */
    suspend fun evaluateSkill(name: String): Scorecard? = runMutex.withLock {
        val dir = skillManager.getSkillDir(name)?.takeIf { it.isDirectory } ?: return@withLock null
        val skillMd = File(dir, "SKILL.md").takeIf { it.isFile }?.readText() ?: return@withLock null
        val body = skillManager.readSkillBody(name) ?: return@withLock null
        var tests = File(dir, SKILL_TESTS_FILE).takeIf { it.isFile }?.readText()?.let(::decodeTests).orEmpty()
        if (tests.size < ForgeTestValidation.MIN_CASES) {
            val answer = draftViaConversation(buildSuitePrompt(name, body)) ?: return@withLock null
            tests = answerObject(answer)?.let { parseTestsAndTools(it).first }.orEmpty()
                .filter { it.input.isNotBlank() && it.rubric.isNotBlank() }
                .take(ForgeTestValidation.MAX_CASES)
            if (ForgeTestValidation.validate(tests, emptyList()) != null) return@withLock null
            skillManager.saveSkillFileBytesAtomically(name, mapOf(SKILL_TESTS_FILE to encodeTests(tests).toByteArray()))
        }
        val card = evaluator.evaluate(name, body, allowedToolsOf(skillMd), tests)
        skillManager.saveSkillFileBytesAtomically(name, mapOf(EVAL_FILE to encodeScorecard(card).toByteArray()))
        card
    }

    internal data class DraftTest(val passed: Boolean, val notes: String)

    /** The original single smoke test, for ledger-failure drafts (they carry no suite). */
    internal suspend fun testDraft(draft: ForgeDraft): DraftTest = try {
        val runner = SkillTestRunner(
            driver = SkillTestRunner.defaultDriver(chatService, conversationRepo, settingsStore),
            skillBodyReader = { draft.body },
            timeoutMs = TEST_TIMEOUT_MS,
        )
        when (val terminal = runner.runOnce(draft.name, forgeProbePrompt(draft)).last()) {
            is SkillTestRunner.TestRunState.Done -> DraftTest(
                passed = terminal.text.isNotBlank(),
                notes = terminal.text.take(200),
            )
            is SkillTestRunner.TestRunState.Error -> DraftTest(false, "${terminal.error}: ${terminal.detail.orEmpty()}".take(200))
            else -> DraftTest(false, "test ended without a result")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("ForgeEngine", "smoke test harness failed", e)
        DraftTest(false, "test harness failed: ${e.message.orEmpty()}".take(200))
    }

    /**
     * Throwaway headless conversation used for drafting. Mirrors the SkillTestRunner driver
     * flow (persist + initialize + mark headless BEFORE send, cleanup in finally).
     */
    private suspend fun draftViaConversation(prompt: String): String? {
        // Load-guarded read: the placeholder can name the wrong
        // current assistant during a cold start.
        val assistantId = settingsStore.settingsFlowRaw.first().getCurrentAssistant().id
        val conv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = assistantId,
            newConversation = true,
        ).copy(title = "[Forge draft]")
        conversationRepo.insertConversation(conv)
        chatService.initializeConversation(conv.id)
        HeadlessConversations.mark(conv.id)
        try {
            chatService.sendMessage(
                conv.id,
                listOf(UIMessagePart.Text(prompt)),
                appOrigin = me.rerere.rikkahub.service.AppOrigin.SKILL_DRAFT,
            )
            val completed: Unit? = withTimeoutOrNull(DRAFT_TIMEOUT_MS) {
                chatService.getGenerationJobStateFlow(conv.id).first { it == null }
                Unit
            }
            if (completed == null) {
                runCatching { chatService.stopGeneration(conv.id) }
                return null
            }
            val fresh = conversationRepo.getConversationById(conv.id) ?: return null
            val lastAssistant = fresh.messageNodes
                .mapNotNull { node -> node.messages.getOrNull(node.selectIndex) }
                .lastOrNull { it.role == MessageRole.ASSISTANT }
                ?: return null
            return lastAssistant.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .trim()
        } finally {
            HeadlessConversations.unmark(conv.id)
            // Through the cancel-aware service: the ledger mark + teardown are what
            // stop a post-done aux save from resurrecting the scratch row (~500 ms).
            runCatching { chatService.deleteConversation(conv) }
        }
    }

    private suspend fun currentModelId(): String {
        val settings = settingsStore.settingsFlowRaw.first()
        return settings.findModelById(settings.getCurrentAssistant().chatModelId)?.id?.toString().orEmpty()
    }

    companion object {
        internal val runMutex = Mutex()
        internal const val MINING_WINDOW_DAYS = 30
        internal const val MINING_LIMIT = 200
        internal const val MIN_RUNS_TO_FORGE = 5
        internal const val DRAFT_TIMEOUT_MS = 3L * 60_000L
        internal const val TEST_TIMEOUT_MS = 3L * 60_000L
        internal const val MAX_PENDING = 3
        internal const val CONVERSATION_LIMIT = 150
        internal const val MIN_USES_TO_IMPROVE = 3
        internal const val IMPROVE_BELOW = 0.6
        /** An improvement of a skill already in use outranks a new one. */
        internal const val IMPROVE_PRIORITY = 10_000

        /** The last eval of a skill, kept next to its SKILL.md. */
        const val EVAL_FILE = ".forge-eval.json"
    }
}

private val scorecardJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; prettyPrint = true }

fun encodeScorecard(card: Scorecard): String = scorecardJson.encodeToString(Scorecard.serializer(), card)

fun decodeScorecard(text: String): Scorecard? = try {
    scorecardJson.decodeFromString(Scorecard.serializer(), text)
} catch (_: IllegalArgumentException) {
    null
}

/** A suite for a skill that came without one (imported or hand-written). */
internal fun buildSuitePrompt(skillName: String, body: String): String = buildString {
    appendLine("Write a test suite for this skill of a personal Android agent.")
    appendLine()
    appendLine("SKILL '$skillName':")
    appendLine(body.take(6000))
    appendLine()
    appendLine("${ForgeTestValidation.MIN_CASES}-${ForgeTestValidation.MAX_CASES} cases, each a realistic request the skill is meant for and a")
    appendLine("rubric saying what a good answer contains.")
    append("""Answer with a single JSON object only: {"tests":[{"input":"...","rubric":"..."}]}""")
}

/**
 * The probe the tester sends: one realistic first request the skill claims to handle. The
 * harness already injects the skill body and says "apply it", so the probe stays a plain
 * task statement.
 */
internal fun forgeProbePrompt(draft: ForgeDraft): String =
    "Apply this skill to one realistic task it is designed for: ${draft.description}. " +
        "Show the skill's steps working end-to-end and end with the result."
