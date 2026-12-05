package me.rerere.rikkahub.automation

import me.rerere.rikkahub.automation.ExternalAutomationDispatcher.TrustResult
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tasker and MacroDroid start the activity with a plain startActivity, and Android only reveals
 * the launching package when the launcher opts in, so the trusted-package list could never match
 * them and every call was rejected. A secret token the owner pastes into the macro identifies them.
 */
class ExternalAutomationTokenTrustTest {

    private val token = "s3cr3t-token-0123456789abcdefABCD"

    private fun classify(
        enabled: Boolean = true,
        caller: String? = null,
        trusted: Set<String> = emptySet(),
        stored: String? = token,
        presented: String? = null,
    ) = classifyTrust(enabled, caller, trusted, stored, presented)

    @Test
    fun `an unidentified caller with the right token is trusted`() {
        assertEquals(TrustResult.Trusted, classify(presented = token))
    }

    @Test
    fun `a wrong or missing token is not`() {
        assertEquals(TrustResult.PendingUserApproval, classify(presented = token.dropLast(1) + "X"))
        assertEquals(TrustResult.PendingUserApproval, classify(presented = token + "X"))
        assertEquals(TrustResult.PendingUserApproval, classify(presented = null))
    }

    @Test
    fun `no token set means no token can match, not even a blank one`() {
        assertEquals(TrustResult.PendingUserApproval, classify(stored = null, presented = ""))
        assertEquals(TrustResult.PendingUserApproval, classify(stored = "", presented = ""))
        assertEquals(TrustResult.PendingUserApproval, classify(stored = "", presented = null))
    }

    @Test
    fun `the master switch still wins over a right token`() {
        assertEquals(TrustResult.Disabled, classify(enabled = false, presented = token))
    }

    @Test
    fun `a verified trusted package still works without a token`() {
        assertEquals(TrustResult.Trusted, classify(caller = "com.example.app", trusted = setOf("com.example.app")))
    }

    @Test
    fun `new tokens are long, url safe and never repeat`() {
        val a = newExternalAutomationToken()
        val b = newExternalAutomationToken()
        org.junit.Assert.assertTrue(a.length >= 32)
        org.junit.Assert.assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        org.junit.Assert.assertNotEquals(a, b)
    }
}
