package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

@Serializable
data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
    /**
     * Wire-up round - true only for PURE, idempotent, non-UI, non-approval reads that are
     * safe to run concurrently with sibling reads in the same step (web searches/fetches,
     * workspace file reads). Approval-gated tools must stay false: the approval flow and
     * the parallel batch condition are mutually exclusive by design.
     */
    val parallelSafe: Boolean = false,
    val execute: suspend (JsonElement) -> List<UIMessagePart>
)

@Serializable
sealed class InputSchema {
    @Serializable
    @SerialName("object")
    data class Obj(
        val properties: JsonObject,
        val required: List<String>? = null,
        /** The schema's `$defs`, which nested `$ref`s in [properties] point at (MCP tools carry them). */
        @SerialName("\$defs")
        val defs: JsonObject? = null,
    ) : InputSchema()
}
