package me.rerere.ai.logging

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * The developer AI log ring holds a REDACTED SUMMARY, never the
 * request itself.
 *
 * The old shape stored `ProviderSetting` + `TextGenerationParams` + the full wire messages,
 * so `apiKey`, Vertex `privateKey`, custom header values (`Authorization: Bearer ...`) and
 * anything the user typed were rendered verbatim by the developer page. Redaction-by-
 * scrubbing is not enough here: the log is a stable in-memory ring that gets screenshotted
 * into bug reports, so the secret must have no field to live in. [Generation] therefore
 * carries only scalars derived from the request.
 *
 * The type and its projection moved here from `:app`
 * because every input already lives in `:ai`; the app-side ring and developer UI consume it
 * through `AgentLogSink`. `AiLogRedactionTest` pins the structural invariant (plus a
 * key/body sentinel assertion) so a future "just add the request object back" change fails.
 */
sealed class AILogging {

    data class Generation(
        val providerType: String,
        val providerName: String,
        val modelName: String,
        val stream: Boolean,
        val temperature: Float?,
        val topP: Float?,
        val maxTokens: Int?,
        val reasoningLevel: String,
        val messageCount: Int,
        val messageChars: Int,
        val roles: String,
        val toolNames: List<String>,
        val customHeaderNames: List<String>,
        val customBodyKeys: List<String>,
        val hasSessionId: Boolean,
        val atMillis: Long,
    ) : AILogging() {

        /** Multi-line, bounded, credential-free rendering for the developer page. */
        fun summaryText(): String = buildString {
            append(providerType).append('/').append(providerName)
            if (modelName.isNotBlank()) append(" model=").append(modelName)
            append(" stream=").append(stream)
            temperature?.let { append(" temp=").append(it) }
            topP?.let { append(" topP=").append(it) }
            maxTokens?.let { append(" maxTokens=").append(it) }
            if (reasoningLevel != "OFF") append(" reasoning=").append(reasoningLevel)
            append('\n')
            append("messages=").append(messageCount)
                .append(" (").append(messageChars).append(" chars)")
            if (roles.isNotBlank()) append(" roles=").append(roles)
            if (toolNames.isNotEmpty()) {
                append('\n').append("tools=").append(toolNames.size).append(':')
                    .append(toolNames.joinToString(","))
            }
            if (customHeaderNames.isNotEmpty()) {
                append('\n').append("header names=").append(customHeaderNames.joinToString(","))
            }
            if (customBodyKeys.isNotEmpty()) {
                append('\n').append("body keys=").append(customBodyKeys.joinToString(","))
            }
            if (hasSessionId) append('\n').append("session=<set>")
        }

        override fun toString(): String = summaryText()
    }

    companion object {
        /**
         * Projects a generation request onto the summary above. This is the ONLY way to
         * construct a log entry; keep it that way (no constructor overload taking the raw
         * request objects, or the redaction contract becomes optional again).
         */
        fun generation(
            params: TextGenerationParams,
            messages: List<UIMessage>,
            providerSetting: ProviderSetting,
            stream: Boolean,
            atMillis: Long = System.currentTimeMillis(),
        ): Generation = Generation(
            providerType = providerSetting.javaClass.simpleName ?: "Provider",
            providerName = providerSetting.name,
            modelName = params.model.displayName.ifBlank { params.model.modelId },
            stream = stream,
            temperature = params.temperature,
            topP = params.topP,
            maxTokens = params.maxTokens,
            reasoningLevel = params.reasoningLevel.name,
            messageCount = messages.size,
            messageChars = messages.sumOf { message -> message.textCharCount() },
            roles = messages
                .groupingBy { it.role.name.lowercase() }
                .eachCount()
                .entries
                .joinToString(",") { (role, count) -> "$role=$count" },
            toolNames = params.tools.map(Tool::name),
            // Header/BODY NAMES only: the values are credentials when the user configured an
            // auth header, and the body can carry provider-specific keys.
            customHeaderNames = params.customHeaders.map { it.name },
            customBodyKeys = params.customBody.map { it.key },
            hasSessionId = !params.sessionId.isNullOrBlank(),
            atMillis = atMillis,
        )

        private fun UIMessage.textCharCount(): Int = parts.sumOf { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.length
                is UIMessagePart.Reasoning -> part.reasoning.length
                else -> 0
            }
        }
    }
}
