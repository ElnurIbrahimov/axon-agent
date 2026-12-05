package me.rerere.rikkahub.data.grok

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 1.5 - the https half of the generated-image URL rule, exercised directly.
 * The private-address half is `withEgressGuard()`'s (see GuardedDnsTest).
 */
class GrokImageUrlPolicyTest {

    @Test
    fun `an https image url is accepted`() {
        requireHttpsImageUrl("https://imagine.x.ai/generated/abc123.png")
    }

    @Test
    fun `a plain http image url is refused`() {
        val error = runCatching {
            requireHttpsImageUrl("http://169.254.169.254/latest/meta-data/")
        }.exceptionOrNull()
        assertTrue("expected an IllegalArgumentException, got $error", error is IllegalArgumentException)
    }

    @Test
    fun `a data url is refused`() {
        val error = runCatching {
            requireHttpsImageUrl("data:image/png;base64,AAAA")
        }.exceptionOrNull()
        assertTrue("expected an IllegalArgumentException, got $error", error is IllegalArgumentException)
    }
}
