package me.rerere.rikkahub.data.grok

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 1.5 - the image URL in a Grok image response is third-party input. It is now
 * fetched through `withEgressGuard()` (which owns the private-address policy and is covered
 * behaviourally by GuardedDnsTest) and only over https, with a body ceiling.
 *
 * The https rule itself is exercised directly in [GrokImageUrlPolicyTest]; the guard wiring is
 * pinned here as source because the provider needs a live endpoint to exercise end to end.
 */
class GrokImageUrlEgressWiringTest {

    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) {
                return File(dir, "app/src/main/java/me/rerere/rikkahub/data/grok/GrokProvider.kt").readText().replace("\r\n", "\n")
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the downloaded image goes through the egress guard, not the shared client`() {
        val text = source()
        assertTrue(
            "the provider image download must use the guarded client, with an image-sized call limit",
            text.contains("val guarded = client.withEgressGuard(callTimeoutMs = 120_000L)"),
        )
        assertTrue(
            "the guarded client must be the one issuing the call",
            text.contains("guarded.newCall("),
        )
        assertTrue(
            "a generated-image body must be bounded",
            text.contains("MAX_IMAGE_BYTES"),
        )
    }
}
