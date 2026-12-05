package me.rerere.rikkahub.data.ai.memory.selfmodel

import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoKinds
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.db.dao.BehaviorDao
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.ForecastDao
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.model.Conversation

private const val TAG = "FailureModes"

/** What lessons.json holds: the lessons, the patterns he deleted (never shown again), the last phrased inputs. */
@Serializable
internal data class LessonsState(
    val lessons: List<Lesson> = emptyList(),
    val suppressed: List<String> = emptyList(),
    @SerialName("inputs_hash")
    val inputsHash: String? = null,
)

/**
 * Memory plan 4.1 - Axon's known failure modes with the owner. Each night [refresh] gathers the
 * last 60 days of events where Axon fell short (see [FailureModeMiner]), clusters them by kind,
 * chat type, model family and direction, keeps clusters of at least three events, and has the
 * fast model word up to five lessons from the top ones in one call ("When X, he wants Y."). A
 * pattern already worded keeps its words, so the same clusters make no call; counts and kinds
 * always come from code. [delete] suppresses a pattern for good.
 *
 * Stored in [file] (files/journal/lessons.json, which backups already carry, so a deleted lesson
 * stays deleted after a restore).
 */
class FailureModes(
    private val behaviorDao: BehaviorDao,
    private val forecastDao: ForecastDao,
    private val beliefDao: BeliefDao,
    private val memoryDao: MemoryDAO,
    private val file: File,
    /** The fast-model call ([me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith], source "lessons"); null = no answer. */
    private val judge: suspend (String) -> String? = { null },
    /** His own recent chats (no incognito, locked or machine chats), for corrections and task checks. */
    private val recentChats: suspend () -> List<Conversation> = { emptyList() },
    /** Model names by model id, for the model family of an event. */
    private val modelNames: suspend () -> Map<String, String> = { emptyMap() },
    /**
     * Z1-A minor: whether a chat is bound to someone else's Telegram chat (the binding, as N21's
     * journal check reads it, not the "[Telegram" title): their words are not his corrections.
     */
    private val othersChat: suspend (kotlin.uuid.Uuid) -> Boolean = { me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(it) },
) {
    companion object {
        /** His chats read a night for corrections and task-check findings. */
        const val CHAT_LIMIT = 60

        /** Where the lessons live, inside files/journal. */
        const val FILE_NAME = "lessons.json"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }

    private val mutex = Mutex()

    /** Tonight's lessons, at most five, saved and returned. */
    suspend fun refresh(nowMs: Long): List<Lesson> {
        val before = mutex.withLock { read() }
        val clusters = FailureModeMiner.clusters(events(nowMs), nowMs, before.suppressed.toSet())
            .take(FailureModeMiner.MAX_LESSONS)
        val known = before.lessons.associateBy { it.id }
        val needing = clusters.filter { it.id !in known }
        val inputsHash = FailureModeMiner.inputsHash(clusters)
        var hash = before.inputsHash
        var worded: Map<String, String> = emptyMap()
        when {
            needing.isEmpty() -> hash = inputsHash
            inputsHash == before.inputsHash -> Log.i(TAG, "lessons: the same patterns as last time; no call")
            else -> {
                val answer = judge(FailureModeMiner.prompt(needing))
                if (answer == null) {
                    // No model or no answer: the same patterns are tried again tomorrow.
                    Log.w(TAG, "lessons: no answer from the fast model for ${needing.size} patterns")
                } else {
                    worded = FailureModeMiner.parse(answer, needing.size).mapKeys { (index, _) -> needing[index].id }
                    hash = inputsHash
                }
            }
        }
        val lessons = clusters.mapNotNull { cluster ->
            val old = known[cluster.id]
            val text = worded[cluster.id] ?: old?.text ?: return@mapNotNull null
            val kinds = listOf(cluster.kind)
            if (old != null && old.text == text && old.count == cluster.count && old.kinds == kinds) {
                old
            } else {
                Lesson(id = cluster.id, text = text, count = cluster.count, kinds = kinds, updatedAt = nowMs)
            }
        }
        return mutex.withLock {
            // He may have deleted a lesson while the call ran: his latest suppressions win.
            val latest = read()
            val suppressed = latest.suppressed.toSet()
            val kept = lessons.filter { it.id !in suppressed }
            write(latest.copy(lessons = kept, inputsHash = hash))
            Log.i(TAG, "lessons: ${clusters.size} patterns of ${FailureModeMiner.MIN_EVENTS}+ events, ${kept.size} lessons")
            kept
        }
    }

    /** The lessons as last saved, none he deleted. */
    suspend fun current(): List<Lesson> = mutex.withLock {
        val state = read()
        val suppressed = state.suppressed.toSet()
        state.lessons.filter { it.id !in suppressed }
    }

    /** Deletes a lesson and suppresses its pattern forever: the same cluster is never shown again. */
    suspend fun delete(lessonId: String) {
        mutex.withLock {
            val state = read()
            write(
                state.copy(
                    lessons = state.lessons.filterNot { it.id == lessonId },
                    suppressed = (state.suppressed + lessonId).distinct(),
                ),
            )
        }
        Log.i(TAG, "lesson $lessonId deleted; its pattern is not shown again")
    }

    /** The last 60 days of events where Axon fell short; a source that fails is logged and left out. */
    internal suspend fun events(nowMs: Long): List<FailureEvent> {
        val since = nowMs - FailureModeMiner.WINDOW_MS
        val names = guarded("model names", emptyMap<String, String>()) { modelNames() }
        val family = { id: String? -> FailureModeMiner.modelFamilyOf(id?.let { names[it] }) }
        val sayDo = guarded("say-do", emptyList<FailureEvent>()) {
            val pairs = behaviorDao.byKindSince(SayDoKinds.REGEN_PAIR, since) + behaviorDao.byKindSince(SayDoKinds.EDIT_PAIR, since)
            FailureModeMiner.pairEvents(pairs, family) +
                FailureModeMiner.rephraseEvents(behaviorDao.byKindSince(SayDoKinds.USER_REPHRASE, since)) +
                FailureModeMiner.denialEvents(behaviorDao.byKindSince(SayDoKinds.TOOL_DENIED, since), family)
        }
        val chats = guarded("chats", emptyList<FailureEvent>()) {
            FailureModeMiner.chatEvents(recentChats().filterNot { HeadlessConversations.isHeadless(it.id) || othersChat(it.id) }, family)
        }
        val misses = guarded("forecasts", emptyList<FailureEvent>()) {
            FailureModeMiner.forecastEvents(forecastDao.byStatus(ForecastStatus.MISS))
        }
        val hyper = guarded("hypercorrections", emptyList<FailureEvent>()) {
            val rows = beliefDao.allBeliefs().filter { FailureModeMiner.isHypercorrection(it) }
            val kinds = rows.map { it.memoryId }.chunked(ID_CHUNK)
                .flatMap { ids -> memoryDao.getByIds(ids) }
                .associate { it.id to memoryKindOf(it.tags) }
            FailureModeMiner.hyperEvents(rows, kinds)
        }
        return (sayDo + chats + misses + hyper).filter { it.atMs >= since }
    }

    private suspend fun <T> guarded(source: String, fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "lessons: the $source source failed; tonight goes without it", e)
        fallback
    }

    private suspend fun read(): LessonsState = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext LessonsState()
        try {
            json.decodeFromString(LessonsState.serializer(), file.readText())
        } catch (e: IllegalArgumentException) {
            // Kept aside, not overwritten: it holds the patterns he deleted.
            val aside = File(file.parentFile, "${file.name}.unreadable-${System.currentTimeMillis()}")
            Log.w(TAG, "${file.name} is unreadable; moved to ${aside.name}", e)
            if (!file.renameTo(aside)) Log.w(TAG, "could not move ${file.name} aside")
            LessonsState()
        }
    }

    private suspend fun write(state: LessonsState) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(LessonsState.serializer(), state))
        if (!temp.renameTo(file)) {
            file.delete()
            if (!temp.renameTo(file)) throw IOException("could not replace ${file.name}")
        }
    }
}

/** Memory ids read per query (SQLite's bound-variable limit). */
private const val ID_CHUNK = 500
