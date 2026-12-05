package me.rerere.ai.provider.providers.google

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol round - the decoder types a prompt block as [me.rerere.ai.provider.stream.PromptBlockedException]
 * (an IOException), but GoogleProvider's onEvent caught only IllegalStateException ahead of the
 * generic skip branch, so a blocked prompt ended as a bare completion: empty reply, no error
 * card, no cross-provider failover. The wiring is a catch-order contract in source, so it is
 * pinned by scanning the provider (same technique as KeyRouletteFailedKeyTest).
 */
class GoogleProviderPromptBlockOrderTest {

    @Test
    fun `prompt-block termination is caught before the generic skip branch`() {
        val source = File(
            "src/main/java/me/rerere/ai/provider/providers/google/GoogleProvider.kt"
        ).readText().replace("\r\n", "\n")

        val blockedCatch = source.indexOf("catch (e: PromptBlockedException)")
        assertTrue(
            "onEvent must catch PromptBlockedException explicitly; without it the typed " +
                "IOException falls into the salvage branch and the " +
                "block is silently swallowed",
            blockedCatch >= 0,
        )
        // deep-10 D3-H1 - the salvage branch now handles SerializationException only.
        val genericCatch = source.indexOf("skipping undecodable chunk")
        assertTrue(
            "PromptBlockedException must be caught before the salvage branch",
            blockedCatch in 1 until genericCatch,
        )
    }

    @Test
    fun `the non-stream path classifies promptFeedback blocks`() {
        val source = File(
            "src/main/java/me/rerere/ai/provider/providers/google/GoogleProvider.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "generateText must read promptFeedback.blockReason and throw PromptBlockedException; " +
                "otherwise a blocked prompt is a status-less error that the retry loop replays " +
                "and failover cannot classify",
            source.contains("promptFeedback") && source.contains("PromptBlockedException(blockedReason)"),
        )
    }
}
