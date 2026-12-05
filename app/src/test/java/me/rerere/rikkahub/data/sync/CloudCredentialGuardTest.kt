package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-25 0.8 - cloud sync uploaded provider API keys in cleartext.
 *
 * S3Sync/WebDavSync called createBackup(includeCredentials = ...) and pushed the ZIP straight to
 * remote storage; the passphrase-bound BackupCipher is only used by the manual export flow. The
 * endpoint check logs when the transport is plain http, which the user never sees.
 */
class CloudCredentialGuardTest {

    @Test
    fun `credentials on a cloud sync are refused, not silently dropped`() {
        val error = assertThrows(IllegalStateException::class.java) {
            requireEncryptableCloudBackup(includeCredentials = true)
        }
        assertTrue(
            "the message must tell the user what to do instead",
            error.message!!.contains("encrypted manual export"),
        )
    }

    @Test
    fun `a backup without credentials is still allowed`() {
        // Database/files/workspace items are unaffected - only the credentials item is refused.
        requireEncryptableCloudBackup(includeCredentials = false)
    }

    @Test
    fun `the encrypted manual export carries credentials`() {
        // The manual export used to run the CLOUD guard too, so selecting Credentials always threw
        // and the only route to move API keys to a new phone was gone.
        assertTrue(requireEncryptedCredentialExport(includeCredentials = true, passphrase = "correct horse"))
    }

    @Test
    fun `a manual export without a passphrase may not carry credentials`() {
        val error = assertThrows(IllegalStateException::class.java) {
            requireEncryptedCredentialExport(includeCredentials = true, passphrase = " ")
        }
        assertTrue(error.message!!.contains("passphrase"))
    }

    @Test
    fun `a manual export without credentials needs no passphrase`() {
        assertFalse(requireEncryptedCredentialExport(includeCredentials = false, passphrase = null))
    }
}
