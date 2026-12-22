package me.rerere.ai.provider.providers.claude

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

/** dig 06 F-02 - dialect resolution: explicit override wins; auto is host-derived. */
class ClaudeThinkingDialectTest {

    private fun setting(baseUrl: String, dialect: String = "auto") =
        ProviderSetting.Claude(baseUrl = baseUrl, thinkingDialect = dialect)

    @Test
    fun `auto picks adaptive only for anthropic's own host`() {
        assertEquals(
            ClaudeThinkingDialect.ADAPTIVE,
            resolveClaudeThinkingDialect(setting("https://api.anthropic.com/v1")),
        )
        assertEquals(
            ClaudeThinkingDialect.ADAPTIVE,
            resolveClaudeThinkingDialect(setting("https://api.anthropic.com")),
        )
    }

    @Test
    fun `auto defaults third-party hosts to the classic dialect`() {
        // The F-02 case: MiniMax's anthropic-compat endpoint rejects the adaptive shape.
        assertEquals(
            ClaudeThinkingDialect.CLASSIC,
            resolveClaudeThinkingDialect(setting("https://api.minimax.io/anthropic/v1")),
        )
        assertEquals(
            ClaudeThinkingDialect.CLASSIC,
            resolveClaudeThinkingDialect(setting("https://gateway.example.com/anthropic/v1")),
        )
    }

    @Test
    fun `explicit overrides win in both directions`() {
        assertEquals(
            ClaudeThinkingDialect.CLASSIC,
            resolveClaudeThinkingDialect(setting("https://api.anthropic.com/v1", "classic")),
        )
        assertEquals(
            ClaudeThinkingDialect.ADAPTIVE,
            resolveClaudeThinkingDialect(setting("https://gateway.example.com/v1", "adaptive")),
        )
    }

    @Test
    fun `a model without a thinking field speaks only effort, whatever the setting`() {
        val caps = thinkingCapsFor("MiniMax-M4")
        for (dialect in listOf("auto", "classic", "adaptive")) {
            assertEquals(
                dialect,
                ClaudeThinkingDialect.ADAPTIVE,
                resolveClaudeThinkingDialect(setting("https://api.minimax.io/anthropic/v1", dialect), caps),
            )
        }
    }
}
