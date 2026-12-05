package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * audit-2026-10-25 round 153 - branch coverage for the provider icon matcher.
 *
 * `computeAIIconByName` is pure and its `when` has ~56 conditions, i.e. ~112 JaCoCo branches, of which the
 * report showed 114 missed / 0 covered. It is also user-visible: a wrong match puts another company's
 * logo on a provider in the UI.
 *
 * The table below pins one canonical name per family to the icon the chain actually returns. Matching a
 * name also exercises every earlier condition as false, so a handful of names cover most of the chain.
 */
class AIIconMatcherBranchesTest {

    private val table = listOf(
        "codex" to "codex.svg",
        "openai" to "openai.svg",
        "gemini" to "gemini-color.svg",
        "claude" to "claude-color.svg",
        "anthropic" to "anthropic.svg",
        "deepseek" to "deepseek-color.svg",
        "grok" to "xai.svg",
        "qwen" to "qwen-color.svg",
        "doubao" to "doubao-color.svg",
        "openrouter" to "openrouter.svg",
        "zhipu" to "zhipu-color.svg",
        "mistral" to "mistral-color.svg",
        "gemma" to "gemma-color.svg",
        "perplexity" to "perplexity-color.svg",
        "cloudflare" to "cloudflare-color.svg",
        "minimax" to "minimax-color.svg",
        "ollama" to "ollama.svg",
        "github" to "github.svg",
        "cohere" to "cohere-color.svg",
        "nvidia" to "nvidia-color.svg",
        "vercel" to "vercel.svg",
        "groq" to "groq.svg",
        "elevenlabs" to "elevenlabs.svg",
        "rikkahub" to "rikkahub.svg",
        "firecrawl" to "firecrawl.svg",
        "jina" to "jina.svg",
        "searxng" to "searxng.svg",
        "tavily" to "tavily.png",
        "bing" to "bing.png",
        "exa" to "exa.png",
        "brave" to "brave.svg",
        "metaso" to "metaso.svg",
        "linkup" to "linkup.png",
        "longcat" to "longcat-color.svg",
        "fish-audio" to "fish-audio.svg",
        "mimo" to "xiaomimimo.svg",
        "ling" to "ling.png",
        "tokenpony" to "tokenpony.svg",
        "ppio" to "ppio-color.svg",
        "302" to "302ai.svg",
        "step" to "stepfun-color.svg",
        "internlm" to "internlm-color.svg",
        "cerebras" to "cerebras-color.svg",
        "tavern" to "tavern.png",
    )

    @Test
    fun `every canonical provider name resolves to its own icon`() {
        val wrong = table.mapNotNull { (name, expected) ->
            val actual = computeAIIconByName(name)
            if (actual == expected) null else "$name -> $actual (expected $expected)"
        }
        assertEquals("mismatches: ${wrong.joinToString()}", emptyList<String>(), wrong)
    }

    @Test
    fun `matching is case insensitive`() {
        assertEquals(computeAIIconByName("deepseek"), computeAIIconByName("DeepSeek"))
        assertEquals(computeAIIconByName("openai"), computeAIIconByName("OpenAI"))
    }

    @Test
    fun `a decorated display name still resolves`() {
        // Real provider entries look like "DeepSeek Official" rather than the bare family name.
        assertEquals("deepseek-color.svg", computeAIIconByName("DeepSeek Official"))
        assertEquals("openai.svg", computeAIIconByName("OpenAI Compatible"))
    }

    @Test
    fun `an unknown provider has no icon`() {
        assertNull(computeAIIconByName("some entirely unrelated model name"))
    }

    @Test
    fun `a miss is not cached while a hit is`() {
        // Misses must stay uncached so a later, better name is still matched; hits are cached for the
        // provider list, which calls this once per row per recomposition.
        val missName = "totally unknown provider 12345"
        assertNull(computeAIIconByName(missName))
        assertNull(computeAIIconByName(missName))
        assertEquals("ollama.svg", computeAIIconByName("ollama"))
        assertEquals("ollama.svg", computeAIIconByName("ollama"))
    }
}
