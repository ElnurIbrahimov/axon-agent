package me.rerere.rikkahub.workflow.trigger

import me.rerere.rikkahub.data.usage.generateBackgroundText
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.ai.tools.local.SensitiveContentDetector
import me.rerere.rikkahub.data.datastore.getCurrentChatModel

/**
 * SOTA round - the notification smart filter's judge: one tiny YES/NO classification of a
 * posted notification against the workflow's natural-language condition, using the user's
 * current chat model. Fail-closed at every step (see [passesLlmCondition]): when it cannot judge
 * the notification does not match, and [onUnavailable] is told once per process.
 */
class NotificationConditionEvaluatorImpl(
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val onUnavailable: (reason: String) -> Unit = {},
) : NotificationConditionEvaluator {

    private val reportedUnavailable = java.util.concurrent.atomic.AtomicBoolean(false)

    /** No match, and the user hears once that the filter is not running. */
    private fun unavailable(reason: String): Boolean {
        if (reportedUnavailable.compareAndSet(false, true)) runCatching { onUnavailable(reason) }
        return false
    }

    /** Verdict cache + minute budget + failure cooldown, shared per process. */
    private val budget = NotificationJudgeBudget()

    override suspend fun matches(
        condition: String,
        packageName: String?,
        title: String?,
        text: String?,
    ): Boolean {
        val signature = NotificationJudgeBudget.signature(condition, packageName, title, text)
        budget.cached(signature)?.let { return it }
        // Load-guarded read; the placeholder would resolve no model and switch the filter off.
        val settings = settingsStore.settingsFlowRaw.first()
        val model = settings.getCurrentChatModel() ?: return unavailable("no chat model is selected")
        val provider = model.findProvider(settings.providers) ?: return unavailable("the chat model has no provider")
        // A chat model on the phone is not asked: every check would push the chat out of its
        // engine (or load the model for a one-word answer due in seconds).
        if (provider.isOnDevice()) return unavailable("the chat model runs on the phone")
        // The model resolves first (cheap), so an unconfigured device never
        // consumes a minute slot.
        if (!budget.allowCall()) return unavailable("too many notifications to judge right now")

        // This prompt is the one place notification content leaves the
        // device. Mask credential-shaped spans (the class the tool gates treat as
        // consent-required: "OTPs, private messages, 2FA") before the judge ever sees them.
        fun masked(value: String?): String {
            val raw = value.orEmpty()
            if (raw.isBlank()) return raw
            val codesMasked = OTP_CONTEXT_REGEX.replace(raw) { match ->
                match.value.replace(OTP_DIGITS_REGEX, "[otp]")
            }
            return if (SensitiveContentDetector.scan(codesMasked).isNotEmpty()) {
                "[sensitive content withheld]"
            } else {
                codesMasked
            }
        }
        val prompt = buildString {
            appendLine("You filter smartphone notifications for a user-defined automation.")
            appendLine("Notification:")
            appendLine("app: ${packageName ?: "unknown"}")
            appendLine("title: ${masked(title)}")
            appendLine("text: ${masked(text)}")
            appendLine("Condition: $condition")
            appendLine("Answer with exactly YES or NO.")
        }
        val result = withTimeoutOrNull(TIMEOUT_MS) {
            runCatching {
                providerManager.getProviderByType(provider).generateBackgroundText(
                    source = "notification_condition",
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Text(prompt)),
                        )
                    ),
                    params = TextGenerationParams(model = model, temperature = 0f, maxTokens = 4),
                )
            }.getOrNull()
        } ?: run {
            budget.recordFailure()
            return unavailable("the model did not answer")
        }

        val answer = result.message.toText().trim().lowercase()
        return when {
            answer.startsWith("yes") -> true.also { budget.recordSuccess(signature, true) }
            answer.startsWith("no") -> false.also { budget.recordSuccess(signature, false) }
            // Unparseable answer: no match rather than a guess, counted against the failure
            // budget - a model that keeps answering prose should not be called for every
            // notification.
            else -> unavailable("the model's answer was not YES or NO").also { budget.recordFailure() }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 8_000L

        /** "code: 123456" / "OTP 4821" style spans (SensitiveContentDetector
         *  does not model bare numeric codes). */
        val OTP_CONTEXT_REGEX = Regex(
            "(?i)(?:otp|one[- ]time|verification|kod|code|pin|şifrə)\\D{0,12}\\d{4,8}"
        )
        val OTP_DIGITS_REGEX = Regex("\\d{4,8}")
    }
}
