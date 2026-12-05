package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 11.3 - provider model-list hygiene. Source-level ratchets: both regressions are
 * invisible without a live provider, and the fork has no MockWebServer in :ai, so the
 * contract is pinned against the sources that define it.
 */
class ProviderListModelsHygieneTest {

    private val providersDir = findProvidersDir()

    private fun findProvidersDir(): File {
        val candidates = listOf(
            File("../ai/src/main/java/me/rerere/ai/provider/providers"),
            File("ai/src/main/java/me/rerere/ai/provider/providers"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("provider sources not found; run from the repo root or app module")
    }

    @Test
    fun `no provider blocks a network call with execute()`() {
        // deep-20 C39d - widened from the literal `newCall(request).execute()` substring: a
        // differently-named receiver used to dodge the scan (the SA token provider was the
        // last real offender; it awaits now).
        val offenders = providersDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().replace("\r\n", "\n").contains(".execute(") }
            .map { it.name }
            .toList()
        assertTrue("blocking execute() still present in: $offenders", offenders.isEmpty())
    }

    @Test
    fun `vertex listModels uses the publisher path and keeps field-less rows`() {
        // deep-20 C39c - `models` 404s on Vertex; the publisher listing omits
        // supportedGenerationMethods, and the old drop made the catalog empty.
        val text = File(providersDir, "google/GoogleProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "Vertex listModels must use publishers/google/models",
            text.contains("publishers/google/models?pageSize=100"),
        )
        assertTrue(
            "a field-less Vertex row must not be dropped",
            text.contains("if (!providerSetting.vertexAI) return@mapNotNull null"),
        )
    }

    @Test
    fun `google listModels surfaces non-2xx as an error`() {
        val text = File(providersDir, "google/GoogleProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "Google listModels must throw httpErrorFromResponse on non-2xx instead of returning emptyList()",
            // deep-10 02-F1 - the read is capped now; the contract (throw on non-2xx) is pinned
            // against the capped call shape instead of the old unbounded body.string().
            Regex("""else \{\s*// Phase 11\.3[\s\S]{0,500}throw me\.rerere\.ai\.util\.httpErrorFromResponse\(response\.code, me\.rerere\.ai\.util\.HttpBodyLimit\.readCappedString\(response, me\.rerere\.ai\.util\.HttpBodyLimit\.ERROR_BYTES\)""")
                .containsMatchIn(text),
        )
    }
}
