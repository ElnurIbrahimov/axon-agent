package me.rerere.ai.provider.providers.claude

import me.rerere.ai.provider.ProviderSetting

/**
 * Anthropic-shaped hosts speak two different thinking dialects:
 *
 * - ADAPTIVE: `thinking: {type: "adaptive", display}` + `output_config.effort` - Anthropic's
 *   current API (the old enabled+budget_tokens shape is rejected on their newest models).
 * - CLASSIC: `thinking: {type: "enabled", budget_tokens: N}` - every third-party
 *   Anthropic-compatible host (MiniMax's /anthropic endpoint up to M3, and most gateways).
 *
 * Sending the wrong one is a hard 4xx on the host, so the choice is per-provider: explicit
 * via [ProviderSetting.Claude.thinkingDialect], otherwise host-derived. Gateways never
 * silently inherit the adaptive shape - unknown hosts default to CLASSIC.
 */
enum class ClaudeThinkingDialect { ADAPTIVE, CLASSIC }

internal fun resolveClaudeThinkingDialect(setting: ProviderSetting.Claude): ClaudeThinkingDialect =
    resolveClaudeThinkingDialect(setting, caps = null)

/**
 * A model that takes no `thinking` field has only the effort to say, whatever is set. Otherwise an
 * explicit setting wins. On "auto", a recognised Claude model decides (a gateway forwarding
 * claude-opus-5-5 needs the adaptive shape too, and Haiku 4.5 needs budget_tokens even on
 * Anthropic's own API); an unrecognised model falls back to the host rule.
 */
internal fun resolveClaudeThinkingDialect(setting: ProviderSetting.Claude, caps: ClaudeCaps?): ClaudeThinkingDialect {
    if (caps?.thinkingField == false) return ClaudeThinkingDialect.ADAPTIVE
    return when (setting.thinkingDialect.lowercase()) {
        "adaptive" -> ClaudeThinkingDialect.ADAPTIVE
        "classic" -> ClaudeThinkingDialect.CLASSIC
        else -> when {
            caps != null -> if (caps.adaptive) ClaudeThinkingDialect.ADAPTIVE else ClaudeThinkingDialect.CLASSIC
            setting.baseUrl.contains("api.anthropic.com") -> ClaudeThinkingDialect.ADAPTIVE
            else -> ClaudeThinkingDialect.CLASSIC
        }
    }
}
