package me.rerere.ai.agent.ports

import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool

/**
 * The generation loop's whole memory seam.
 *
 * The loop used to own the memory tools, the per-turn prompt selection, the user profile and
 * the usage stamping, all through `MemoryRepository`. This port keeps the data layer in
 * `:app`: the loop passes plain [MemorySnapshot]s and receives a ready prompt block plus the
 * exact ids it carried.
 */
data class MemorySnapshot(
    val id: Int,
    val content: String,
    val pinned: Boolean = false,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    /** The stored tags ("kind:preference,importance:high,food"): the prompt sorts by kind. */
    val tags: String? = null,
)

/** The volatile memory prompt (profile + memories) and the rows it actually included. */
data class MemoryPromptBlock(
    val text: String = "",
    val usedIds: List<Int> = emptyList(),
    /**
     * Each row of [usedIds] as it was served, and the profile, stamped the way
     * [AgentMemory.servedStamps] stamps them now; filled by [AgentMemory.sizedPrompt]. A chat on
     * the phone compares the two on its next turn, and cannot keep a prompt with a row that has none.
     */
    val stamps: Map<Int, Int> = emptyMap(),
)

interface AgentMemory {
    /** Build the memory create/edit/delete + search tools for one assistant. */
    fun buildTools(
        json: Json,
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        conversationId: String?,
    ): List<Tool>

    /**
     * Profile + per-turn memories prompt, with the post-cap ids for usage stamping.
     *
     * [contextTokens] is the generating model's window. The block is
     * volatile (it rides the last user message and is therefore never cache-eligible), so it has
     * to fit the SMALLEST model the user actually runs: a fixed cap gave a 4k-context local model
     * the same section as a 200k cloud model, where the memory text alone could exceed its whole
     * window. Null keeps the historical default budget.
     */
    suspend fun prompt(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        memories: List<MemorySnapshot>,
        contextTokens: Int? = null,
    ): MemoryPromptBlock

    /**
     * [prompt] sized in characters instead of from a context window, for a model on the phone: its
     * prompt budget comes from how fast it reads, so the app's binding keeps the text within
     * [maxChars]. [memoriesOnly] leaves out the profile and the journal (the few memories that ride
     * one message). The default, for bindings without sizing, serves [prompt] as it is, and nothing
     * for [memoriesOnly].
     */
    suspend fun sizedPrompt(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        memories: List<MemorySnapshot>,
        maxChars: Int,
        memoriesOnly: Boolean = false,
    ): MemoryPromptBlock = if (memoriesOnly) MemoryPromptBlock() else prompt(assistantId, useGlobalMemory, memories)

    /**
     * A stamp of each memory in [ids] as the prompt would serve it now (its text, its pin, its tags,
     * whether it may be shown at all) and of the profile, by id. A chat on the phone keeps the
     * memories it was sent in its cached prompt; when a stamp no longer matches the one the prompt
     * was built with ([MemoryPromptBlock.stamps]: a memory edited, deleted, archived, marked stale or
     * put out of the prompt, the profile rewritten) that prompt is built again. [sharedPool]: the
     * recall also read the pool every member of a room shares. A memory that is gone, in no pool the
     * recall reads, or may not be shown has no stamp; a failed read stamps nothing at all. The
     * default stamps nothing.
     */
    suspend fun servedStamps(
        assistantId: Uuid,
        useGlobalMemory: Boolean,
        ids: Collection<Int>,
        sharedPool: Boolean = false,
    ): Map<Int, Int> = emptyMap()

    /**
     * When the profile of this memory scope last lost something the owner deleted (epoch ms); null
     * when it never did, or cannot be read. A cloud chat's stored context blocks built before that
     * still hold the old profile, so they are sent no more. The default knows of none.
     */
    suspend fun profileForgotAt(assistantId: Uuid, useGlobalMemory: Boolean): Long? = null

    /** Stamp usage after a completed turn (never for a failed/cancelled one). */
    suspend fun markUsed(ids: List<Int>)

    /**
     * Memory plan 4.2 - text for the END of the stable (cacheable) system prefix: the self-model,
     * rebuilt only at night and byte-identical between turns. Unlike [prompt] it is never
     * volatile, so it must not change from turn to turn. "" when there is none (the default, so
     * other implementations need not know it).
     */
    suspend fun stablePrefix(assistantId: String, useGlobalMemory: Boolean): String = ""
}
