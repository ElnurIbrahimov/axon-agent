package me.rerere.rikkahub.data.ai

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND
import me.rerere.rikkahub.data.ai.memory.belief.BeliefDefaults
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.SelfModelEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.extractEntityCandidates

/**
 * The app-side binding for [AgentMemory]. The repository,
 * entity extractor, selection caps, supersession window and profile formatting stay in
 * `:app`; `GenerationLoop` only sees snapshots and a ready prompt block.
 */
class AppAgentMemory(
    private val memoryRepo: MemoryRepository,
    private val journal: me.rerere.rikkahub.data.ai.memory.JournalStore,
    /** M5 - the open-loop ledger; its tool rides with the memory tools. Null leaves it out. */
    private val commitments: me.rerere.rikkahub.data.commitments.CommitmentStore? = null,
    /** Memory plan 4.2 - where the self-model rows live. Null: no self-model. */
    private val beliefDao: BeliefDao? = null,
    /** Memory plan 4.2 - the live settings (the self-model switch, each assistant's memory switch). Null: no self-model. */
    private val settings: StateFlow<Settings>? = null,
) : AgentMemory {

    /** The self-model row served per scope, kept while its built time stays the same. */
    private val selfModelServed = ConcurrentHashMap<String, SelfModelEntity>()

    override fun buildTools(
        json: Json,
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        conversationId: String?,
    ): List<Tool> {
        val scope = scopeId(assistantId, useGlobalMemory)
        return buildMemoryTools(
            json = json,
            onCreation = { content, provenance ->
                // Phase 9.7 - provenance: stamp the producing conversation.
                // Route through the paraphrase merge like every other
                // write path. addMemory dedupes only on EXACT normalized text, and the tool
                // description asks the model to judge similarity itself - exactly what small
                // models do badly - so a model rephrasing a fact it already stored used to stack a
                // second row that then competed with the first at recall.
                val saved = memoryRepo.reconcileExtracted(
                    scope,
                    content,
                    sourceConversationId = conversationId,
                    // Memory plan 1.7 - where it came from (memory_tool `source` / `hedge`): a new
                    // row starts from it; a merge counts as him saying it again only when he said it.
                    provenance = provenance.copy(conversationId = conversationId),
                )
                // Tool-written rows join the entity graph.
                val entityNames = extractEntityCandidates(content)
                if (entityNames.isNotEmpty()) {
                    runCatching {
                        memoryRepo.attachEntities(saved.id, scope, entityNames)
                    }.onFailure { throwable ->
                        Log.w("GenerationLoop", "memory tool entity attach failed", throwable)
                    }
                }
                saved
            },
            onUpdate = { id, content ->
                // Tool edits/deletes are pinned to the recall scope.
                memoryRepo.updateContent(id, content, scope)
            },
            onDelete = { id ->
                memoryRepo.deleteMemory(id, scope)
            },
            onSearch = { query, limit ->
                // A hit the assistant looked up counts as use, so an archived memory it still
                // needs comes back at the next decay pass. Only this tool path: the UI searches
                // share searchForTool and must not stamp anything. Memory tools are never
                // offered to an incognito chat, so it leaves no trace here either.
                memoryRepo.searchForTool(scope, query, limit).also { found ->
                    memoryRepo.markMemoriesUsed(found.map { it.id })
                }
            },
            onHistory = { id -> memoryRepo.revisionsFor(id) },
            onClassify = { id, kind ->
                // The saved row stands; only its kind tag is missing when this fails.
                try {
                    memoryRepo.setKind(id, kind)
                    // Memory plan 3.4 - "remember my idea" lands on the Ideas page too.
                    if (kind == me.rerere.rikkahub.data.ai.memory.IDEA_KIND) {
                        memoryRepo.ideas?.let { ideas ->
                            ideas.record(
                                memoryId = id,
                                status = me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus.ACTIVE,
                                why = null,
                                reviveIf = null,
                                originType = ideas.chatOriginOf(conversationId),
                                originRef = conversationId,
                                statusExplicit = false,
                            )
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("GenerationLoop", "memory tool kind tag failed", e)
                }
            },
            // memory_search hits say how they are known when that is not a plain fact he said.
            onBeliefs = { rows -> beliefViewsFor(rows) },
            // A save is confirmed by reading its row back from this scope.
            onReadBack = { id -> memoryRepo.contentInScope(id, scope) },
        ) + listOfNotNull(commitments?.let { me.rerere.rikkahub.data.ai.tools.commitmentsTool(it, conversationId) })
    }

    override suspend fun prompt(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        memories: List<MemorySnapshot>,
        contextTokens: Int?,
    ): MemoryPromptBlock {
        val scope = scopeId(assistantId, useGlobalMemory)
        val asMemories = promptRows(assistantId, useGlobalMemory, memories)
        // Memory plan 1.7 - how each row is known. Rows he asked Axon not to bring up are never
        // selected, so they are neither shown nor stamped as used.
        val beliefs = beliefViewsFor(asMemories)
        // Fit the section to the generating model's window.
        val budget = memoryBudgetFor(contextTokens)
        val selected = selectMemories(asMemories, budget, beliefs)
        // Usage is stamped only after the turn completes (loop calls markUsed).
        val previous = supersessionsOf(selected)
        val memoryText = buildMemoryPrompt(
            memories = asMemories,
            budget = budget,
            beliefs = beliefs,
            selected = selected,
            previous = previous,
        )
        // The stable "About the user" profile rides ahead of the per-turn
        // memories with the same data-not-instructions framing.
        val profileText = profilePrompt(profileRow(scope))
        val journalText = journalPrompt(useGlobalMemory)
        return MemoryPromptBlock(
            text = profileText + memoryText + journalText,
            usedIds = selected.map { it.id },
        )
    }

    /**
     * For a model on the phone the section has a size in characters, from its prompt budget,
     * instead of a share of its window. The profile comes first, the journal only when it leaves the
     * memories at least as much room, and the memories take the rest. Rows are priced only roughly
     * (the headings and "previous" lines are not), so the section is built, measured and built
     * smaller until it fits. The section comes with its stamps: each row as it was served (the
     * snapshot the recall read, not the row as it is now), and the profile as it was read.
     */
    override suspend fun sizedPrompt(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        memories: List<MemorySnapshot>,
        maxChars: Int,
        memoriesOnly: Boolean,
    ): MemoryPromptBlock {
        if (maxChars <= 0) return MemoryPromptBlock()
        val scope = scopeId(assistantId, useGlobalMemory)
        val asMemories = promptRows(assistantId, useGlobalMemory, memories)
        val beliefs = beliefViewsFor(asMemories)
        val profile = if (memoriesOnly) null else profileRow(scope)
        val profileText = if (memoriesOnly) "" else profilePrompt(profile).takeIf { it.length <= maxChars }.orEmpty()
        // Stamped whether it fits or not: a profile that changes may fit next time.
        val profileStamps = if (memoriesOnly) emptyMap<Int, Int>() else mapOf(PROFILE_STAMP to profileStamp(profile?.content))
        var room = maxChars - profileText.length
        val journalText = if (memoriesOnly) "" else journalPrompt(useGlobalMemory).takeIf { it.length * 2 <= room }.orEmpty()
        room -= journalText.length
        var rowChars = room
        repeat(SIZED_PROMPT_ATTEMPTS) {
            if (rowChars <= 0) return MemoryPromptBlock(text = profileText + journalText, stamps = profileStamps)
            val budget = memoryBudgetForChars(rowChars)
            val chosen = selectMemories(asMemories, budget, beliefs)
            if (chosen.isEmpty()) return MemoryPromptBlock(text = profileText + journalText, stamps = profileStamps)
            val memoryText = buildMemoryPrompt(
                memories = asMemories,
                budget = budget,
                beliefs = beliefs,
                selected = chosen,
                previous = supersessionsOf(chosen),
            )
            if (memoryText.length <= room) {
                return MemoryPromptBlock(
                    text = profileText + memoryText + journalText,
                    usedIds = chosen.map { it.id },
                    stamps = profileStamps + chosen.associate { row -> row.id to rowStamp(row.content, row.pinned, row.tags) },
                )
            }
            rowChars -= maxOf(memoryText.length - room, rowChars / 4)
        }
        return MemoryPromptBlock(text = profileText + journalText, stamps = profileStamps)
    }

    /**
     * The rows of [ids] in the pools the recall reads (the scope, and with [sharedPool] the pool
     * every member of a room shares) as the prompt would serve them now, stamped by their text, pin
     * and tags, and the profile under [PROFILE_STAMP]. A row that is gone, in another pool or that
     * he asked not to bring up has no stamp. Unreadable: no stamps at all, so a chat on the phone
     * builds its prompt again rather than keep one that may be stale.
     */
    override suspend fun servedStamps(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        ids: Collection<Int>,
        sharedPool: Boolean,
    ): Map<Int, Int> {
        val scope = scopeId(assistantId, useGlobalMemory)
        val pools = if (sharedPool) listOf(scope, MemoryRepository.GLOBAL_MEMORY_ID).distinct() else listOf(scope)
        return try {
            val wanted = ids.filter { it >= 0 }
            val rows = pools.flatMap { pool -> memoryRepo.rowsInScope(pool, wanted) }
            val beliefs = beliefViewsFor(rows)
            val profile = memoryRepo.getUserProfile(scope)
            rows.filter { beliefs[it.id]?.quiet != true }
                .associate { row -> row.id to rowStamp(row.content, row.pinned, row.tags) }
                .plus(PROFILE_STAMP to profileStamp(profile?.content))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("GenerationLoop", "memory stamps unreadable for $scope: a chat on the phone builds its prompt again; a cloud chat keeps its blocks", e)
            emptyMap()
        }
    }

    /**
     * [memories] as prompt rows. A habit (kind:behavior) the served self-model already carries rides
     * the stable prefix; recalling it as well would say it twice. Habits the block leaves out (not
     * sure enough, past the first five) and every habit before the first night stay in recall.
     */
    private suspend fun promptRows(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        memories: List<MemorySnapshot>,
    ): List<AssistantMemory> {
        val selfModel = stablePrefix(assistantId.toString(), useGlobalMemory)
        return memories
            .filterNot { memoryKindOf(it.tags) == BEHAVIOR_KIND && inSelfModel(selfModel, it.content) }
            .map { snapshot ->
                AssistantMemory(
                    id = snapshot.id,
                    content = snapshot.content,
                    pinned = snapshot.pinned,
                    createdAt = snapshot.createdAt,
                    updatedAt = snapshot.updatedAt,
                    tags = snapshot.tags,
                )
            }
    }

    /** What the [selected] rows said before a recent change, for their "previous" lines. */
    private suspend fun supersessionsOf(selected: List<AssistantMemory>): Map<Int, me.rerere.rikkahub.data.repository.Supersession> =
        if (selected.isEmpty()) {
            emptyMap()
        } else {
            runCatching {
                memoryRepo.recentSupersessions(
                    selected.map { it.id },
                    System.currentTimeMillis() - MemoryRepository.RECENT_SUPERSESSION_WINDOW_MS,
                )
            }.getOrDefault(emptyMap())
        }

    /** The profile row of [scope]: null when there is none, or when it cannot be read (logged). */
    private suspend fun profileRow(scope: String): AssistantMemory? =
        runCatching { memoryRepo.getUserProfile(scope) }
            .onFailure { Log.w("GenerationLoop", "profile load failed", it) }
            .getOrNull()

    /** The "About the user" block of [profileRow], "" when there is none. */
    private fun profilePrompt(profileRow: AssistantMemory?): String = buildUserProfilePrompt(
        profile = profileRow?.content,
        // The profile used to be the only injected block with no
        // age signal, so a stale one read as current truth indefinitely.
        updatedAt = profileRow?.updatedAt ?: profileRow?.createdAt,
    )

    /**
     * The decision journal's track record and yesterday's episode. The journal is written from the
     * shared-memory chats, so only an assistant on shared memory sees it.
     */
    private suspend fun journalPrompt(useGlobalMemory: Boolean): String =
        if (!useGlobalMemory) "" else runCatching {
            me.rerere.rikkahub.data.ai.memory.buildJournalPrompt(
                journal.allEntries(),
                journal.allEpisodes(),
                java.time.LocalDate.now(),
            )
        }.onFailure { Log.w("GenerationLoop", "journal prompt failed", it) }.getOrDefault("")

    override suspend fun profileForgotAt(assistantId: Uuid, useGlobalMemory: Boolean): Long? {
        val scope = scopeId(assistantId, useGlobalMemory)
        return try {
            memoryRepo.profileForgotAt(scope)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("GenerationLoop", "when the profile of $scope last lost a memory is unreadable; the chat keeps its blocks", e)
            null
        }
    }

    override suspend fun markUsed(ids: List<Int>) {
        if (ids.isEmpty()) return
        memoryRepo.markMemoriesUsed(ids)
    }

    /**
     * Memory plan 4.2 - the scope's self-model, built at night by SelfModelBuilder, for the end of
     * the stable system prefix. "" unless the self-model switch and the assistant's memory are on.
     * The served text changes only when the row's built time does, and a failed read serves the
     * last one: a prefix flipping to "" and back would miss the cache twice.
     */
    override suspend fun stablePrefix(assistantId: String, useGlobalMemory: Boolean): String {
        val dao = beliefDao ?: return ""
        if (!selfModelOn(assistantId)) return ""
        val scope = if (useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistantId
        val served = selfModelServed[scope]
        val row = try {
            dao.getSelfModel(scope)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("GenerationLoop", "self-model read failed for $scope; the last one is served", e)
            return served?.text.orEmpty()
        }
        if (row == null) {
            selfModelServed.remove(scope)
            return ""
        }
        if (served != null && served.builtAt == row.builtAt) return served.text
        selfModelServed[scope] = row
        return row.text
    }

    /** The self-model is wired, its switch is on, and the assistant has memory on. */
    private fun selfModelOn(assistantId: String): Boolean {
        if (beliefDao == null) return false
        val current = settings?.value ?: return false
        if (!current.memorySelfModel) return false
        return current.assistants.firstOrNull { it.id.toString() == assistantId }?.enableMemory == true
    }

    /** Whether [selfModel] carries this habit: its first words, on one line as the block writes them. */
    private fun inSelfModel(selfModel: String, content: String): Boolean {
        if (selfModel.isEmpty()) return false
        val head = content.replace(WHITESPACE, " ").trim().take(HABIT_MATCH_CHARS)
        return head.isNotEmpty() && selfModel.contains(head)
    }

    private fun scopeId(assistantId: Uuid, useGlobalMemory: Boolean): String =
        if (useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistantId.toString()

    /**
     * Beliefs for [rows]: the stored ones, and [BeliefDefaults] for rows not backfilled yet. Empty
     * when the store keeps no beliefs (no database) or the read fails: the section is then served
     * exactly as before beliefs existed.
     */
    private suspend fun beliefViewsFor(rows: List<AssistantMemory>): Map<Int, BeliefView> {
        if (rows.isEmpty()) return emptyMap()
        val ledger = memoryRepo.beliefs ?: return emptyMap()
        val stored = try {
            ledger.views(rows.map { it.id })
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("GenerationLoop", "belief read failed; memories served without provenance", e)
            return emptyMap()
        }
        return rows.associate { row ->
            val view = stored[row.id] ?: BeliefDefaults.of(
                memoryId = row.id,
                tags = row.tags,
                pinned = row.pinned,
                reviewedAt = row.reviewedAt,
                content = row.content,
            )
            row.id to view
        }
    }
}

/** A habit counts as carried by the self-model when this much of its start is in the block (it cuts lines at 110). */
private const val HABIT_MATCH_CHARS = 80

/** Builds of a sized memory section before it gives up on the rows. */
private const val SIZED_PROMPT_ATTEMPTS = 4

/** The profile's key among the stamps (memory ids are never negative). */
private const val PROFILE_STAMP = -1

/** A row as the prompt shows it: its text, its pin and its tags (its kind, an archive or a stale mark...). */
private fun rowStamp(content: String, pinned: Boolean, tags: String?): Int = listOf(content, pinned, tags.orEmpty()).hashCode()

/** The profile as it was read; none and an unreadable one stamp alike. */
private fun profileStamp(content: String?): Int = content?.hashCode() ?: 0

private val WHITESPACE = Regex("\\s+")
