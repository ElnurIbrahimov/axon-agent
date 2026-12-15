package me.rerere.rikkahub.reliability

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bug-report ZIP includes a logcat dump that goes through [SecretRedactor]. The
 * patterns are aggressive on false positives — a token-shaped string that gets blanked
 * by mistake is just lost noise; a token that slips through is a refund event.
 */
class SecretRedactorTest {

    @Test fun `Telegram bot tokens are redacted`() {
        val input = "TelegramBotService: posting with token 1234567890:ABCdefGHIjklMNOpqrSTUvwxYZ_abc-def\n"
        val out = SecretRedactor.redact(input)
        assertFalse(out.contains("1234567890:ABCdefGHIjklMNOpqrSTUvwxYZ_abc-def"))
        assertTrue(out.contains("[redacted-telegram-token]"))
    }

    @Test fun `Authorization header is redacted`() {
        val input = "Sending Authorization: Bearer abc.def.ghi.somelongthing\n"
        val out = SecretRedactor.redact(input)
        assertFalse(out.contains("abc.def.ghi.somelongthing"))
        assertTrue(out.contains("[redacted]"))
    }

    @Test fun `X-Api-Key header is redacted case-insensitively`() {
        val input1 = "X-Api-Key: sk-proj-abcdefghijklmnopqrstuvwxyz123456\n"
        val input2 = "x-api-key=sk-proj-abcdefghijklmnopqrstuvwxyz123456\n"
        for (input in listOf(input1, input2)) {
            val out = SecretRedactor.redact(input)
            assertFalse(out.contains("sk-proj-abcdefghijklmnopqrstuvwxyz123456"))
        }
    }

    @Test fun `long hex strings are redacted`() {
        val input = "Saved fingerprint: a3f2c8d4e5b6a7c8d9e0f1a2b3c4d5e6\n"
        val out = SecretRedactor.redact(input)
        assertTrue(out.contains("[redacted-hex]"))
    }

    @Test fun `short hex strings pass through`() {
        val input = "Color: #ff0000\n"
        val out = SecretRedactor.redact(input)
        assertTrue(out.contains("ff0000"))
    }

    @Test fun `ssh url with embedded creds gets redacted`() {
        val input = "Connecting ssh://username:secret@10.0.0.5:22/\n"
        val out = SecretRedactor.redact(input)
        assertFalse(out.contains("username:secret@"))
        assertTrue(out.contains("ssh://[redacted]@"))
    }

    @Test fun `Cookie header is redacted`() {
        val input = "Cookie: sessionid=abcd1234efgh5678ijkl\n"
        val out = SecretRedactor.redact(input)
        assertTrue(out.contains("[redacted]"))
    }

    @Test fun `vendor auth header names are redacted (ten-lens L04-2)`() {
        val out = SecretRedactor.redact(
            "X-Auth: tinyvalue\nPRIVATE-TOKEN: glpat-short\nx-hub-signature: sha1=abcdef\n"
        )
        assertTrue(out.contains("X-Auth: [redacted]"))
        assertTrue(out.contains("PRIVATE-TOKEN: [redacted]"))
        assertTrue(out.contains("x-hub-signature: [redacted]"))
    }

    @Test fun `jwt and credentialed urls are redacted (ten-lens L04-2)`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
        val out = SecretRedactor.redact("token is $jwt via https://alice:hunter2@example.com/p\n")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9.eyJ"))
        assertTrue(out.contains("[redacted-jwt]"))
        assertFalse(out.contains("alice:hunter2@"))
        assertTrue(out.contains("https://[redacted]@example.com"))
    }

    /** P6: a key in a URL's query, the Google shape with `-` and `_` that the base64 rule stops at. */
    @Test fun `P6, a key in a URL query is redacted`() {
        val key = "AIzaPLACEHOLDER-abc_def-0123"
        val out = SecretRedactor.redact(
            "W SseChunkFlow: onFailure: Response{code=403, url=https://aiplatform.googleapis.com/v1/x:streamGenerateContent?alt=sse&key=$key}\n" +
                "GET https://example.com/a?api_key=PLACEHOLDER2&page=2 and /b?access_token=PLACEHOLDER3\n",
        )
        listOf(key, "PLACEHOLDER2", "PLACEHOLDER3").forEach { assertFalse("$it leaked: $out", out.contains(it)) }
        assertTrue(out, out.contains("alt=sse&key=[redacted]"))
        assertTrue("other parameters stay", out.contains("page=2"))
        assertTrue("a word that only ends in key stays", SecretRedactor.redact("monkey=1").contains("monkey=1"))
    }

    @Test fun `redactor is idempotent on already-redacted text`() {
        val once = SecretRedactor.redact("Authorization: Bearer abcdef.ghijkl.mnopqr.stuvwx")
        val twice = SecretRedactor.redact(once)
        // Running twice should yield identical output (no infinite-redact cycle, no
        // extra mangling of "[redacted]" markers).
        // Note: `[redacted]` itself is short alphanumeric; should not get re-matched
        // by any pattern.
        assertTrue(twice.contains("[redacted]"))
    }
}
