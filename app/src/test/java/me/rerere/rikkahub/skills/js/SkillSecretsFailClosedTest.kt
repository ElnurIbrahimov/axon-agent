package me.rerere.rikkahub.skills.js

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D8-S4 - the skill secret store fell back to base64 when the Keystore failed and wrote
 * it behind a marker, so the UI reported a saved secret that was in fact plaintext. The write
 * must now fail closed; the marker stays readable so secrets stored by older builds still load.
 */
class SkillSecretsFailClosedTest {

    private val src = File("src/main/java/me/rerere/rikkahub/skills/js/SkillSecretsStore.kt")
        .readText().replace("\r\n", "\n")

    @Test
    fun `set refuses to store when encryption fails`() {
        assertTrue(
            "set must return a Boolean so the caller can surface a refusal",
            Regex("fun set\\(skillName: String, secretName: String, value: String\\): Boolean")
                .containsMatchIn(src),
        )
        assertTrue(
            "a null encrypt result aborts the write",
            src.contains("val encrypted = encrypt(value) ?: return false"),
        )
    }

    @Test
    fun `no plaintext fallback is written`() {
        val encryptBody = src.substringAfter("private fun encrypt(plain: String)")
            .substringBefore("private fun decrypt")
        assertFalse(
            "the encrypt path must not encode the plaintext",
            encryptBody.contains("encode(plain.toByteArray"),
        )
        assertFalse(
            "the encrypt path must not return the fallback marker",
            encryptBody.contains("FALLBACK_IV_MARKER"),
        )
    }

    @Test
    fun `legacy fallback secrets still decrypt`() {
        assertTrue(
            "decrypt keeps the marker branch so previously stored secrets still read",
            src.substringAfter("private fun decrypt").contains("FALLBACK_IV_MARKER"),
        )
    }
}
