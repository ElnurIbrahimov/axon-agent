package me.rerere.rikkahub.eval.room

import android.app.Application
import java.nio.file.Files
import java.nio.file.Paths
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.buildWireMessages
import me.rerere.rikkahub.data.usage.helperCostOf
import me.rerere.rikkahub.room.CommitDecision
import me.rerere.rikkahub.room.CommittedReply
import me.rerere.rikkahub.room.RoomCommit
import me.rerere.rikkahub.room.RoomReplyLength
import me.rerere.rikkahub.room.RoomTurnInputs
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.WakeReason
import me.rerere.rikkahub.room.buildRoomPromptContext
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * The room quality bench (plan item 14). Not part of the gate: app/build.gradle.kts excludes it
 * unless Gradle runs with -ProomEval. See docs/references/rooms-evals.md.
 *
 * About 20 everyday kinds of question go through four setups: one agent; a blind round (the
 * @everyone cue: every member answers without seeing the others); the room's own in-turn round (the
 * host answers first, then each other member in turn reads everything said so far and adds, reacts
 * or stays quiet); and the same in-turn round with members on different models. A judge from
 * another model family reads each round and says, per reply, how many new ideas it adds, whether it
 * mostly repeats an earlier reply and whether it disagrees with one. The report gives, per setup,
 * the repeat rate, new ideas per reply, the disagreement rate, the median time to the first word,
 * the cost per question and the judge's usefulness score.
 *
 * Driving the real room engine (ChatService, the generation loop, memory recall, tools) from a JVM
 * test is too heavy, so the bench calls the providers directly with the requests a member gets:
 * its system prompt is a persona plus the room's own preamble, and its messages are the room's
 * projected history with the wake's cue ([buildRoomPromptContext] and [buildWireMessages], the
 * production builders). What it leaves out: memory recall and its relevance check, the router,
 * tools (so room_pass is never offered and a member stays quiet with the PASS word the rules keep
 * for models without tools), hand-offs after the round, the 16-character hold before a bubble
 * shows, and thinking (reasoning is off).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomBenchEval {

    private class BenchModel(val label: String, val setting: ProviderSetting.OpenAI, val model: Model)

    private class Member(val id: Uuid, val name: String, val role: String, val persona: String)

    private class Reply(
        val member: Member,
        val text: String,
        val firstWordMs: Long?,
        val endedMs: Long,
        val usd: Double?,
        val tokens: Long,
        val failure: String?,
    )

    private val members = listOf(
        Member(
            Uuid.random(), "Juno", "plans, travel and people; warm and concrete",
            "You are Juno, the owner's planner: plans, travel, logistics and people. Warm, concrete and practical.",
        ),
        Member(
            Uuid.random(), "Rex", "numbers, costs and risks; blunt and sceptical",
            "You are Rex, the owner's numbers person: costs, risks and the maths behind a choice. Blunt and sceptical; you say when something does not add up.",
        ),
        Member(
            Uuid.random(), "Sage", "research and evidence; careful about what is known",
            "You are Sage, the owner's researcher: evidence, sources and what is actually known. Careful; you say how sure you are.",
        ),
    )
    private val host = members.first()
    private val names = members.associate { it.id to it.name }
    private val roles = members.associate { it.id to it.role }
    private val conversationId = Uuid.random()

    /** Everyday kinds of question: type, then the message. */
    private val questions = listOf(
        "trip choice" to "Sintra or Évora for two days next weekend? I want cool weather and a short drive from Lisbon.",
        "money decision" to "I have 3,000 euros saved. Pay off a 21% card balance or keep it as an emergency fund?",
        "health habit" to "I fall asleep very late most nights. What is the one change that would help most?",
        "research critique" to "I want to claim a small model beats much bigger ones on a reasoning benchmark through architecture alone. What would a reviewer attack first?",
        "architecture choice" to "For on-device memory in my Android app: SQLite full-text search or a small vector index?",
        "quick fact" to "How long can an EU citizen stay in Georgia without a visa?",
        "day plan" to "Plan my Saturday: a run, groceries, three hours of coding and dinner with friends at 7.",
        "job choice" to "Remote startup job at 5,000 euros a month, or a stable bank job at 3,500. Which?",
        "naming" to "Name ideas for an AI app that remembers everything about you?",
        "concept opinion" to "Is mixture of experts just ensembling with extra steps?",
        "debugging" to "My Kotlin app freezes for two seconds when it opens a chat with 500 messages. Where do I look first?",
        "learning plan" to "I want to read mechanistic interpretability papers seriously. In what order?",
        "gift" to "A gift for a friend's 30th birthday, under 80 euros?",
        "cooking" to "I have eggs, tomatoes, an onion, feta and bread. Dinner in 15 minutes?",
        "support" to "I'm burned out after shipping three releases this month. How do I recover without losing momentum?",
        "estimate" to "Roughly how many Android developers are there in Portugal?",
        "what do you all think" to "What do you all think: should I open-source my side project?",
        "habit change" to "I keep starting new projects before finishing old ones. How do I stop?",
        "Azerbaijani" to "Bu həftə sonu Bakıda nə edək? Hava soyuq olacaq.",
        "challenge me" to "I think bigger context windows make RAG obsolete. Am I wrong?",
    )

    private fun prop(key: String): String? = System.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun benchModel(prefix: String, fallbackId: String? = null, fallbackUrl: String? = null, fallbackKey: String? = null): BenchModel? {
        val id = prop("$prefix.id") ?: fallbackId ?: return null
        val baseUrl = prop("$prefix.baseUrl") ?: fallbackUrl ?: error("$prefix.baseUrl is not set (research-eval.local.properties)")
        val apiKey = prop("$prefix.apiKey") ?: fallbackKey ?: error("$prefix.apiKey is not set (research-eval.local.properties)")
        // Prices are USD per million tokens, as vendors list them; without them cost reads n/a.
        val model = Model(
            modelId = id,
            displayName = id,
            pricePromptPerToken = prop("$prefix.priceIn")?.toDoubleOrNull()?.div(1_000_000),
            priceCompletionPerToken = prop("$prefix.priceOut")?.toDoubleOrNull()?.div(1_000_000),
        )
        return BenchModel(id, ProviderSetting.OpenAI(name = prefix, apiKey = apiKey, baseUrl = baseUrl, models = listOf(model)), model)
    }

    @Test
    fun bench() = runBlocking {
        val main = benchModel(
            "room.eval.model.1",
            fallbackId = prop("research.eval.model"),
            fallbackUrl = prop("research.eval.baseUrl"),
            fallbackKey = prop("research.eval.apiKey"),
        ) ?: error("room.eval.model.1.id (or research.eval.model) is not set (research-eval.local.properties)")
        val mixed = listOf(main) + (2..MAX_MODELS).mapNotNull { benchModel("room.eval.model.$it") }
        val judgeModel = benchModel("room.eval.judge")
            ?: error("room.eval.judge.id is not set: the judge must be a model from another family than the members")
        val label = prop("room.eval.label") ?: "run"
        val owner = prop("room.eval.owner") ?: "Owner"
        val count = prop("room.eval.questions")?.toIntOrNull()?.coerceIn(1, questions.size) ?: questions.size

        val client = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()
        val providers = ProviderManager(client, RuntimeEnvironment.getApplication())

        val setups = buildList {
            add(ONE)
            add(WAVE)
            add(IN_TURN)
            if (mixed.size >= 2) add(MIXED)
        }
        val results = setups.associateWith { mutableListOf<RoundRecord>() }
        var judgeUsd = 0.0
        val detail = StringBuilder()
        for ((type, question) in questions.take(count)) {
            detail.appendLine("### $type").appendLine().appendLine("> $question").appendLine()
            for (setup in setups) {
                val round = when (setup) {
                    ONE -> oneAgent(providers, main, question)
                    WAVE -> blindWave(providers, { main }, question, owner)
                    IN_TURN -> inTurn(providers, { main }, question, owner)
                    else -> inTurn(providers, { member -> mixed[members.indexOf(member) % mixed.size] }, question, owner)
                }
                val (verdict, cost) = judgeRound(providers, judgeModel, round)
                judgeUsd += cost ?: 0.0
                val judged = round.copy(verdict = verdict)
                results.getValue(setup).add(judged)
                detail.appendLine(
                    "- **$setup**: first word ${judged.firstWordMs?.let { "${it} ms" } ?: "n/a"}, " +
                        "${judged.replies.size} shown, ${judged.passed} passed, ${judged.reacted} reacted, " +
                        "${judged.folded} folded, ${judged.failed} failed, useful ${verdict?.useful ?: "n/a"}",
                )
                judged.replies.forEachIndexed { index, (name, text) ->
                    val mark = verdict?.replies?.getOrNull(index)?.let { v ->
                        " (new ${v.newIdeas}${if (v.repeats) ", repeats" else ""}${if (v.disagrees) ", disagrees" else ""})"
                    }.orEmpty()
                    detail.appendLine("  - $name$mark: ${text.replace('\n', ' ').take(DETAIL_REPLY_MAX)}")
                }
            }
            detail.appendLine()
        }

        val memberFamilies = mixed.map { RoomBenchScore.familyOf(it.label) }.toSet()
        val sameFamily = RoomBenchScore.familyOf(judgeModel.label) in memberFamilies
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val report = buildString {
            appendLine("# Room bench: $label ($stamp)")
            appendLine()
            appendLine("- members: ${members.joinToString { "${it.name} (${it.role})" }}; ${host.name} leads")
            appendLine("- model: `${main.label}`; mixed room: ${if (mixed.size >= 2) mixed.joinToString { "`${it.label}`" } else "skipped (one model configured)"}")
            appendLine("- judge: `${judgeModel.label}`" + (if (sameFamily) " **(same family as a member: the scores may flatter it)**" else ""))
            appendLine("- in-turn cue: ${WakeReason.CHIME.name}; room side-talk cap $ROOM_CHAT_TOKENS tokens, one agent, the host and a blind round $ONE_AGENT_TOKENS")
            appendLine("- $count questions; judge cost ${String.format(java.util.Locale.ROOT, "$%.4f", judgeUsd)}")
            appendLine()
            append(RoomBenchScore.table(results.map { (setup, rounds) -> setup to RoomBenchScore.score(rounds) }))
            appendLine()
            appendLine("Repeat and disagreement rates count replies after the first in a round. First word: from send to the")
            appendLine("first visible text (the host's, or the fastest member's in a blind round); no router, recall or hold.")
            appendLine()
            appendLine("## Questions")
            appendLine()
            append(detail)
        }
        val dir = Paths.get("build/room-eval").also { Files.createDirectories(it) }
        Files.writeString(dir.resolve("bench-$label-$stamp.md"), report)
        println(report)
    }

    /** A 1:1 chat with the lead: its persona and the question, nothing of the room. */
    private suspend fun oneAgent(providers: ProviderManager, model: BenchModel, question: String): RoundRecord {
        val start = System.currentTimeMillis()
        val reply = streamReply(providers, model, listOf(UIMessage.system(host.persona), UIMessage.user(question)), ONE_AGENT_TOKENS, start, host)
        return settle(question, listOf(reply), { WakeReason.MENTIONED }, reply.firstWordMs)
    }

    /** A blind round (the @everyone cue): every member answers the owner's message at once, seeing nobody else's answer. */
    private suspend fun blindWave(providers: ProviderManager, modelOf: (Member) -> BenchModel, question: String, owner: String): RoundRecord {
        val ownerMessage = UIMessage.user(question)
        val start = System.currentTimeMillis()
        val replies = coroutineScope {
            members.map { member ->
                val wake = RoomWake(member.id, isLast = false, reason = WakeReason.EVERYONE)
                async { streamReply(providers, modelOf(member), roomRequest(member, wake, listOf(ownerMessage), owner), tokensFor(wake.reason), start, member) }
            }.awaitAll()
        }
        return settle(question, replies.sortedBy { it.endedMs }, { WakeReason.EVERYONE }, replies.mapNotNull { it.firstWordMs }.minOrNull())
    }

    /**
     * The room's in-turn round: the host answers first; then each other member, one at a time,
     * reads everything shown so far and adds, reacts or stays quiet (the CHIME cue). A reply joins
     * what the next member reads only when the room would show it ([RoomCommit.decide] posts it).
     */
    private suspend fun inTurn(
        providers: ProviderManager,
        modelOf: (Member) -> BenchModel,
        question: String,
        owner: String,
    ): RoundRecord {
        val ownerMessage = UIMessage.user(question)
        val start = System.currentTimeMillis()
        val others = members.filter { it !== host }
        val leadWake = RoomWake(host.id, isLast = false, reason = WakeReason.HOST, othersDue = others.isNotEmpty())
        val lead = streamReply(providers, modelOf(host), roomRequest(host, leadWake, listOf(ownerMessage), owner), tokensFor(leadWake.reason), start, host)
        val replies = mutableListOf(lead)
        if (lead.failure == null && lead.text.isNotBlank()) {
            val transcript = mutableListOf(ownerMessage, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(lead.text)), speakerId = host.id))
            val shown = mutableListOf(CommittedReply(host.id, Uuid.random(), lead.text))
            for (member in others) {
                val wake = RoomWake(member.id, isLast = false, reason = WakeReason.CHIME, addressedBy = host.id)
                val reply = streamReply(providers, modelOf(member), roomRequest(member, wake, transcript.toList(), owner), tokensFor(wake.reason), start, member)
                replies += reply
                if (reply.failure != null || reply.text.isBlank()) continue
                val decision = RoomCommit.decide(
                    text = reply.text,
                    usedTools = false,
                    wake = wake,
                    selfName = member.name,
                    names = names,
                    committed = shown.toList(),
                )
                if (decision == CommitDecision.Post) {
                    transcript += UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(reply.text)), speakerId = member.id)
                    shown += CommittedReply(member.id, Uuid.random(), reply.text)
                }
            }
        }
        return settle(question, replies, { if (it === host) WakeReason.HOST else WakeReason.CHIME }, lead.firstWordMs)
    }

    /** The output cap the app gives [reason] (RoomReplyLength): side talk is capped, the rest answers as one agent would. */
    private fun tokensFor(reason: WakeReason): Int =
        if (RoomReplyLength.of(reason).capped) ROOM_CHAT_TOKENS else ONE_AGENT_TOKENS

    /** What a member is sent for [wake]: persona plus the room preamble, then the projected room and the cue. */
    private fun roomRequest(self: Member, wake: RoomWake, transcript: List<UIMessage>, owner: String): List<UIMessage> {
        val context = buildRoomPromptContext(
            RoomTurnInputs(
                conversationId = conversationId,
                speaker = self.id,
                wake = wake,
                hostId = host.id,
                members = members.map { it.id },
                names = names,
                roles = roles,
                ownerName = owner,
            ),
        ) ?: error("a room of ${members.size} always has a room context")
        val wire = buildWireMessages(
            internalMessages = transcript,
            volatileBlock = "",
            roomTurnCue = context.cue,
            projection = context.projection,
        )
        return listOf(UIMessage.system(self.persona + "\n\n" + context.preamble)) + wire
    }

    /** One streamed call: its text, when its first visible word came (from the round's start), its price. */
    private suspend fun streamReply(
        providers: ProviderManager,
        bench: BenchModel,
        messages: List<UIMessage>,
        maxTokens: Int,
        roundStart: Long,
        member: Member,
    ): Reply {
        val text = StringBuilder()
        var firstWord: Long? = null
        var usage: TokenUsage? = null
        var failure: String? = null
        try {
            withTimeout(CALL_TIMEOUT_MS) {
                providers.getProviderByType(bench.setting)
                    .streamText(bench.setting, messages, TextGenerationParams(model = bench.model, temperature = 0.7f, maxTokens = maxTokens))
                    .collect { chunk ->
                        if (chunk is StreamChunk.TextDelta) {
                            if (firstWord == null && chunk.text.isNotBlank()) firstWord = System.currentTimeMillis() - roundStart
                            text.append(chunk.text)
                        } else if (chunk is StreamChunk.Usage) {
                            usage = chunk.usage
                        }
                    }
            }
        } catch (timeout: TimeoutCancellationException) {
            failure = "timed out"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            failure = e.message ?: e.javaClass.simpleName
        }
        // A provider that reports no usage is estimated at about four characters a token.
        val counted = usage ?: TokenUsage(promptTokens = messages.sumOf { it.toText().length } / 4, completionTokens = text.length / 4)
        val cost = helperCostOf(bench.model, counted)
        return Reply(member, text.toString().trim(), firstWord, System.currentTimeMillis() - roundStart, cost?.usd, cost?.tokens ?: 0, failure)
    }

    /** What he would see of a round: the room's own commit rules decide pass, reaction and near-copy. */
    private fun settle(question: String, replies: List<Reply>, wakeOf: (Member) -> WakeReason, firstWordMs: Long?): RoundRecord {
        val committed = mutableListOf<CommittedReply>()
        val shown = mutableListOf<Pair<String, String>>()
        var passed = 0
        var reacted = 0
        var folded = 0
        var failed = 0
        for (reply in replies) {
            if (reply.failure != null) {
                failed++
                continue
            }
            val decision = RoomCommit.decide(
                text = reply.text,
                usedTools = false,
                wake = RoomWake(reply.member.id, isLast = false, reason = wakeOf(reply.member)),
                selfName = reply.member.name,
                names = names,
                committed = committed.toList(),
            )
            when {
                decision is CommitDecision.Duplicate -> folded++
                decision is CommitDecision.React -> reacted++
                decision == CommitDecision.Post && reply.text.isNotBlank() -> {
                    committed += CommittedReply(reply.member.id, Uuid.random(), reply.text)
                    shown += reply.member.name to reply.text
                }
                else -> passed++
            }
        }
        val priced = replies.mapNotNull { it.usd }
        return RoundRecord(
            question = question,
            replies = shown,
            passed = passed,
            reacted = reacted,
            folded = folded,
            failed = failed,
            firstWordMs = firstWordMs?.takeIf { shown.isNotEmpty() || reacted > 0 },
            usd = priced.takeIf { it.isNotEmpty() }?.sum(),
            tokens = replies.sumOf { it.tokens },
        )
    }

    /** The judge's verdict on a round with something shown, and what the judging cost. */
    private suspend fun judgeRound(providers: ProviderManager, judge: BenchModel, round: RoundRecord): Pair<RoundVerdict?, Double?> {
        if (round.replies.isEmpty()) return null to null
        val result = try {
            withTimeout(CALL_TIMEOUT_MS) {
                providers.getProviderByType(judge.setting).generateText(
                    judge.setting,
                    listOf(UIMessage.user(RoomBenchScore.judgePrompt(round.question, round.replies))),
                    TextGenerationParams(model = judge.model, temperature = 0f, maxTokens = JUDGE_TOKENS),
                )
            }
        } catch (timeout: TimeoutCancellationException) {
            println("judge timed out")
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            println("judge failed: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        if (result == null) return null to null
        return RoomBenchScore.parse(result.message.toText(), round.replies.size) to helperCostOf(judge.model, result.usage)?.usd
    }

    private companion object {
        const val ONE = "one agent"
        const val WAVE = "blind round"
        const val IN_TURN = "in turn"
        const val MIXED = "mixed-model room"
        const val MAX_MODELS = 6

        /** What a room's side talk gets (RoomOutputCap); a 1:1 answer and the host keep a normal cap. */
        const val ROOM_CHAT_TOKENS = 400
        const val ONE_AGENT_TOKENS = 1_200
        const val JUDGE_TOKENS = 800
        const val CALL_TIMEOUT_MS = 90_000L
        const val DETAIL_REPLY_MAX = 400
    }
}
