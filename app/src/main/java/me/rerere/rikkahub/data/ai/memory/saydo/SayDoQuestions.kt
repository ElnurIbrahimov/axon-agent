package me.rerere.rikkahub.data.ai.memory.saydo

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import java.time.Instant
import java.time.ZoneId
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceInput
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceKeys
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceWeights
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.isSuspectStale
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val TAG = "SayDoQuestions"
private const val DAY_MS = 24L * 60 * 60 * 1000

/**
 * "Which is true?": a preference he stated ([memoryId], [said]) against a habit counted from what
 * he did ([behaviorMemoryId], [did]: [k] of [n]) that points the other way on [dimension].
 */
data class SayDoQuestion(
    val memoryId: Int,
    val behaviorMemoryId: Int,
    val dimension: String,
    val said: String,
    val did: String,
    val k: Int,
    val n: Int,
)

/** His answer: what he said is true, what he does is, it depends, or don't ask about this again. */
enum class SayDoChoice { SAID, DID, DEPENDS, DONT_ASK }

/** Which way a stated preference about reply length points. */
internal enum class LengthPreference { LONG, SHORT }

/**
 * Memory plan 2.2 - when what he says and what he does disagree, ask him, at most once a day
 * (his choice). A `kind:preference` memory in the shared pool maps to reply length through an
 * English, Russian and Azerbaijani lexicon; a reply-length habit pointing the other way with a
 * posterior of at least [ASK_AT] over [MIN_VOTES] votes, not asked before, is the question.
 * Once he answered, the same dimension is asked again only when the habit flipped direction,
 * and not before [FLIP_WAIT_MS]; "Don't ask" ends it for good.
 */
class SayDoQuestions(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    companion object {
        const val ASK_AT = 0.75
        const val MIN_VOTES = 8
        const val FLIP_WAIT_MS = 30 * DAY_MS

        private const val KEY_SHOWN_DAY = "question_day"
        private const val KEY_SHOWN_PREFERENCE = "question_preference"
        private const val KEY_SHOWN_BEHAVIOR = "question_behavior"
        private const val KEY_ASKED = "asked_"
        private const val KEY_NEVER = "never_"
    }

    private val prefs by lazy { context.applicationContext.getSharedPreferences(SAY_DO_PREFS, Context.MODE_PRIVATE) }

    /**
     * Today's question, or null. The first one found on a day is the day's only one: it stays
     * until he answers it, and no other is asked that day.
     */
    suspend fun pending(nowMs: Long): SayDoQuestion? {
        val ledger = memoryRepository.beliefs ?: return null
        val today = dayOf(nowMs)
        val candidates = candidates(ledger, nowMs)
        if (prefs.getString(KEY_SHOWN_DAY, null) == today) {
            val preference = prefs.getInt(KEY_SHOWN_PREFERENCE, -1)
            val behavior = prefs.getInt(KEY_SHOWN_BEHAVIOR, -1)
            return candidates.firstOrNull { it.memoryId == preference && it.behaviorMemoryId == behavior }
        }
        val first = candidates.firstOrNull() ?: return null
        prefs.edit {
            putString(KEY_SHOWN_DAY, today)
            putInt(KEY_SHOWN_PREFERENCE, first.memoryId)
            putInt(KEY_SHOWN_BEHAVIOR, first.behaviorMemoryId)
        }
        return first
    }

    /**
     * His answer is owner evidence. SAID: for the preference, and the habit goes quiet. DID: for
     * the habit, against the preference, which is marked possibly outdated. DEPENDS: both kept,
     * with a note. DONT_ASK: both marked asked, and this dimension is never asked again.
     */
    suspend fun answer(question: SayDoQuestion, choice: SayDoChoice, nowMs: Long) {
        val ledger = memoryRepository.beliefs ?: run {
            Log.w(TAG, "no belief ledger; the answer to #${question.memoryId} is not recorded")
            return
        }
        val direction = ledger.behaviorRows().firstOrNull { it.memoryId == question.behaviorMemoryId }
            ?.let { BeliefLedger.behaviorDirectionOf(it.metaJson) }
        val day = dayOf(nowMs)
        when (choice) {
            SayDoChoice.SAID -> {
                ledger.addEvidence(question.memoryId, owner(+1, day, "he said this holds over what he does"))
                ledger.setQuiet(question.behaviorMemoryId, true)
                ledger.markAsked(question.behaviorMemoryId, nowMs)
            }
            SayDoChoice.DID -> {
                ledger.addEvidence(question.behaviorMemoryId, owner(+1, day, "he said what he does is true"))
                ledger.addEvidence(question.memoryId, owner(-1, day, "he said what he does is true instead"))
                memoryRepository.setSuspectStale(question.memoryId, true)
                ledger.markAsked(question.memoryId, nowMs)
                ledger.markAsked(question.behaviorMemoryId, nowMs)
            }
            SayDoChoice.DEPENDS -> {
                val note = EvidenceInput(
                    polarity = 0,
                    channel = EvidenceChannel.OWNER,
                    independenceKey = "saydo:${question.dimension}:$day",
                    weight = 0.0,
                    note = "he said it depends",
                )
                ledger.addEvidence(question.memoryId, note)
                ledger.addEvidence(question.behaviorMemoryId, note)
                ledger.markAsked(question.behaviorMemoryId, nowMs)
            }
            SayDoChoice.DONT_ASK -> {
                ledger.markAsked(question.memoryId, nowMs)
                ledger.markAsked(question.behaviorMemoryId, nowMs)
                prefs.edit { putBoolean(KEY_NEVER + question.dimension, true) }
            }
        }
        prefs.edit { putString(KEY_ASKED + question.dimension, "${direction.orEmpty()}|$nowMs") }
    }

    private fun owner(polarity: Int, day: String, note: String) = EvidenceInput(
        polarity = polarity,
        channel = EvidenceChannel.OWNER,
        independenceKey = EvidenceKeys.owner(day),
        weight = EvidenceWeights.OWNER_CONFIRM,
        note = note,
    )

    /** Every open disagreement, the best-attested habit first. */
    private suspend fun candidates(ledger: BeliefLedger, nowMs: Long): List<SayDoQuestion> {
        val habits = ledger.behaviorRows().filter {
            !it.quiet && it.dimension?.substringBefore('@') == BehaviorDimensions.REPLY_LENGTH
        }
        if (habits.isEmpty()) return emptyList()
        val habitMemories = memoryRepository.getByIds(habits.map { it.memoryId }).associateBy { it.id }
        val preferences = memoryRepository.getGlobalMemories().filter {
            memoryKindOf(it.tags) == "preference" && !isArchivedMemory(it.tags) && !isSuspectStale(it.tags)
        }
        if (preferences.isEmpty()) return emptyList()
        val preferenceBeliefs = ledger.views(preferences.map { it.id })
        val out = mutableListOf<Pair<Double, SayDoQuestion>>()
        for (preference in preferences) {
            if (preferenceBeliefs[preference.id]?.quiet == true) continue
            val stated = lengthPreferenceOf(preference.content) ?: continue
            for (habit in habits) {
                val dimension = habit.dimension ?: continue
                val direction = BeliefLedger.behaviorDirectionOf(habit.metaJson) ?: continue
                val opposite = (stated == LengthPreference.LONG && direction == BehaviorDimensions.SHORTER) ||
                    (stated == LengthPreference.SHORT && direction == BehaviorDimensions.LONGER)
                if (!opposite) continue
                val k = habit.didK ?: continue
                val n = habit.didN ?: continue
                val p = BehaviorBeliefs.posterior(k, n)
                if (n < MIN_VOTES || p < ASK_AT) continue
                val memory = habitMemories[habit.memoryId] ?: continue
                if (!askable(dimension, direction, habit.askedAt, nowMs)) continue
                out += p to SayDoQuestion(preference.id, habit.memoryId, dimension, preference.content, memory.content, k, n)
            }
        }
        return out.sortedWith(
            compareByDescending<Pair<Double, SayDoQuestion>> { it.first }
                .thenByDescending { it.second.n }
                .thenBy { it.second.memoryId }
                .thenBy { it.second.behaviorMemoryId },
        ).map { it.second }
    }

    /** Never asked; or asked about the other direction at least [FLIP_WAIT_MS] ago (the habit flipped). */
    private fun askable(dimension: String, direction: String, askedAt: Long?, nowMs: Long): Boolean {
        if (prefs.getBoolean(KEY_NEVER + dimension, false)) return false
        val record = prefs.getString(KEY_ASKED + dimension, null) ?: return askedAt == null
        val askedDirection = record.substringBefore('|')
        val askedMs = record.substringAfter('|', "").toLongOrNull() ?: return false
        return askedDirection.isNotEmpty() && askedDirection != direction && nowMs - askedMs >= FLIP_WAIT_MS
    }

    private fun dayOf(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
}

// The lexicon, folded like every match (foldForMatch): ətraflı reads "etrafli", qısa "qisa".
private val LONG_WORDS = setOf("detailed", "detail", "details", "thorough", "thoroughly")
private val SHORT_WORDS = setOf("short", "shorter", "brief", "briefly", "concise", "concisely")
private val LONG_STEMS = listOf("подробн", "детальн", "etrafli", "genis")
private val SHORT_STEMS = listOf("коротк", "кратк", "лаконичн", "qisa", "yigcam")

/** A negated preference ("doesn't like short answers") is left alone: its direction is not safe to read. */
private val NEGATIONS = setOf("not", "dont", "doesnt", "never", "no", "dislike", "dislikes", "hate", "hates", "avoid", "avoids", "не", "нет", "никогда", "yox", "deyil")
private val NEGATION_STEMS = listOf("ненавид", "sevmir", "istemir", "xoslamir")
private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

/** Whether [content] states a liking for long or short replies; null when it says neither, both, or with a negation. */
internal fun lengthPreferenceOf(content: String): LengthPreference? {
    val tokens = foldForMatch(content).replace("'", "").replace("’", "")
        .split(NON_WORD).filter { it.isNotEmpty() }
    if (tokens.any { token -> token in NEGATIONS || NEGATION_STEMS.any { token.startsWith(it) } }) return null
    val inDepth = tokens.zipWithNext().any { (a, b) -> a == "in" && b == "depth" }
    val long = inDepth || tokens.any { token -> token in LONG_WORDS || LONG_STEMS.any { token.startsWith(it) } }
    val short = tokens.any { token -> token in SHORT_WORDS || SHORT_STEMS.any { token.startsWith(it) } }
    return when {
        long && !short -> LengthPreference.LONG
        short && !long -> LengthPreference.SHORT
        else -> null
    }
}
