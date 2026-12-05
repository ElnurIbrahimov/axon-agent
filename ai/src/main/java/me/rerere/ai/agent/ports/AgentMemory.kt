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
