package me.rerere.rikkahub.data.repository

import java.util.Base64
import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider

/**
 * Column-level AES-256-GCM for saved SSH secrets.
 *
 * Reuses the preferences-store envelope ([PrefsFileCipher], device-bound AndroidKeyStore
 * key) at the STRING level: sealed values are the Base64 of `MAGIC || iv || ciphertext`.
 * Legacy plaintext values (pre-fix rows, or non-Base64 text) pass through [open] unchanged
 * so an upgraded app keeps reading its existing hosts; [SshHostRepository] re-saves them
 * sealed at boot. Losing the keystore key makes sealed values undecryptable - [open]
 * reports that as null (the same "credential gone" contract the prefs stores use) rather
 * than crashing a tool call. Cross-device restore implications are documented in
 * docs/references/backup-secrets-portability.md: SSH credentials are
 * deliberately NOT portable - re-enter them after restoring on another device.
 */
object SshSecretCodec {

    fun isSealed(value: String): Boolean {
        val bytes = runCatching { Base64.getDecoder().decode(value) }.getOrNull() ?: return false
        return PrefsFileCipher.isWrapped(bytes)
    }

    /** Seals one secret column value. Null/empty pass through; already-sealed is idempotent. */
    fun seal(
        plain: String?,
        keyProvider: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
    ): String? {
        if (plain.isNullOrEmpty()) return plain
        if (isSealed(plain)) return plain
        val wrapped = PrefsFileCipher.wrap(plain.toByteArray(Charsets.UTF_8), keyProvider)
        return Base64.getEncoder().encodeToString(wrapped)
    }

    /** Opens a sealed value; legacy plaintext passes through; undecryptable becomes null. */
    fun open(
        value: String?,
        keyProvider: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
    ): String? {
        if (value.isNullOrEmpty()) return value
        val bytes = runCatching { Base64.getDecoder().decode(value) }.getOrNull() ?: return value
        if (!PrefsFileCipher.isWrapped(bytes)) return value
        return runCatching {
            String(PrefsFileCipher.unwrap(bytes, keyProvider), Charsets.UTF_8)
        }.getOrNull()
    }
}
