package me.rerere.rikkahub.data.forge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Forge round - drafting parse + validation. The model's answer is untrusted input: fences,
 * prose, oversized fields, slugs that collide, and credential-shaped strings must all be
 * rejected before anything is staged.
 */
class ForgeDrafterTest {

    private val minimalJson = """
        {"name":"summarize-inbox","title":"Summarize inbox","description":"Condense unread mail into a digest.",
         "body":"Step 1. Read unread mail.\nStep 2. Summarize.","rationale":"User reruns digests weekly.",
         "evidence":["run-1"]}
    """.trimIndent()

    @Test
    fun `clean json parses and validates`() {
        val draft = parseForgeDraft(minimalJson, emptySet()).getOrThrow()
        assertEquals("summarize-inbox", draft.name)
        assertEquals(listOf("run-1"), draft.evidence)
    }

    @Test
    fun `fenced json with surrounding prose still parses`() {
        val raw = "Here is my answer:\n```json\n$minimalJson\n```\nHope that helps!"
        val draft = parseForgeDraft(raw, emptySet()).getOrThrow()
        assertEquals("summarize-inbox", draft.name)
    }

    @Test
    fun `empty object means nothing to forge`() {
        val result = parseForgeDraft("{}", emptySet())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("nothing to forge"))
    }

    @Test
    fun `non-json answer is rejected`() {
        assertTrue(parseForgeDraft("I could not think of anything.", emptySet()).isFailure)
        assertTrue(parseForgeDraft("", emptySet()).isFailure)
    }

    @Test
    fun `name collisions are rejected`() {
        val result = parseForgeDraft(minimalJson, setOf("summarize-inbox"))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("already exists"))
    }

    @Test
    fun `invalid slug is rejected`() {
        val bad = minimalJson.replace("\"summarize-inbox\"", "\"Summarize Inbox!\"")
        // lowercase() normalizes case but the space + bang must still fail the slug regex
        val result = parseForgeDraft(bad, emptySet())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("name must match"))
    }

    @Test
    fun `oversized body is rejected`() {
        val huge = minimalJson.replace("Step 2. Summarize.", "x".repeat(ForgeDraftValidation.MAX_BODY_CHARS + 1))
        val result = parseForgeDraft(huge, emptySet())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("body"))
    }

    @Test
    fun `credential-shaped bodies are rejected`() {
        val leaky = minimalJson.replace(
            "Step 2. Summarize.",
            "Use key sk-abcdefghijklmnopqrstuvwxyz0123456789ABCD when calling the API."
        )
        val result = parseForgeDraft(leaky, emptySet())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("credential"))
    }

    @Test
    fun `auth headers are rejected`() {
        val leaky = minimalJson.replace(
            "Step 2. Summarize.",
            "Send header: Authorization: Bearer abcdef123456 then continue."
        )
        assertTrue(parseForgeDraft(leaky, emptySet()).isFailure)
    }

    @Test
    fun `prompt carries the digest and existing names but no conversation content`() {
        val digest = MiningDigest(
            windowDays = 30,
            runCount = 9,
            byKind = mapOf("cron" to 9),
            byStatus = mapOf("failed" to 4),
            failureClusters = listOf(FailureCluster("timeout", 4)),
            recentFailures = listOf(FailureSample("r1", "cron", "TIMEOUT: slow fetch")),
        )
        val prompt = buildForgeDraftPrompt(digest, setOf("existing-skill"))
        assertTrue(prompt.contains("runs=9"))
        assertTrue(prompt.contains("timeout"))
        assertTrue(prompt.contains("existing-skill"))
        assertTrue(prompt.contains("r1"))
    }

    @Test
    fun `probe prompt uses the description`() {
        val probe = forgeProbePrompt(
            ForgeDraft("a-b", "t", "Condense unread mail into a digest.", "body", "why", emptyList())
        )
        assertTrue(probe.contains("Condense unread mail into a digest."))
    }
}
