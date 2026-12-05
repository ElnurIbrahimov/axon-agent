package me.rerere.rikkahub.ui.components.message.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/** Model names read the way their makers write them, in the chip, the header, the picker and the reply line. */
class PrettyModelNameTest {

    @Test
    fun `ids read as names`() {
        assertEquals("DeepSeek V4.1 Flash", prettyModelName("deepseek-v4.1-flash"))
        assertEquals("Claude Opus 4.5", prettyModelName("claude-opus-4-5"))
        assertEquals("Gemini 2.5 Flash Lite", prettyModelName("gemini-2.5-flash-lite"))
        assertEquals("Llama 3.3 70B Versatile", prettyModelName("llama-3.3-70b-versatile"))
        assertEquals("Kimi K2 0905 Preview", prettyModelName("kimi-k2-0905-preview"))
        assertEquals("Qwen3 235B A22B", prettyModelName("qwen3-235b-a22b"))
    }

    @Test
    fun `brands keep their own spelling`() {
        assertEquals("GPT-4o mini", prettyModelName("gpt-4o-mini"))
        assertEquals("GPT-5", prettyModelName("gpt-5"))
        assertEquals("GLM-4.6", prettyModelName("glm-4.6"))
        assertEquals("o3-mini", prettyModelName("o3-mini"))
    }

    @Test
    fun `a vendor path drops its prefix and a cased id keeps its casing`() {
        assertEquals("Claude Sonnet 4.5", prettyModelName("anthropic/claude-sonnet-4.5"))
        assertEquals("Qwen2.5 72B Instruct", prettyModelName("Qwen/Qwen2.5-72B-Instruct"))
        assertEquals("", prettyModelName(""))
    }

    @Test
    fun `a chosen name wins, a raw or missing one reads as the id`() {
        assertEquals("My work model", prettyModelName("My work model", "gpt-5"))
        assertEquals("GPT-5", prettyModelName("", "gpt-5"))
        assertEquals("DeepSeek V4.1 Flash", prettyModelName("deepseek-v4.1-flash", "deepseek-v4.1-flash"))
    }

    @Test
    fun `a name typed onto the prefilled id reads as one name`() {
        // shots/41: the add-model form filled the name with the id, then "Flash" was typed after it.
        assertEquals("DeepSeek Flash", prettyModelName("deepseek-flashFlash", "deepseek-flash"))
        assertEquals("GPT-4o (work)", prettyModelName("gpt-4o (work)", "gpt-4o"))
    }
}
