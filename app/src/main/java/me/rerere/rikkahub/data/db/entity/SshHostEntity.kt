package me.rerere.rikkahub.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A saved SSH host the LLM (or user) can reference by name.
 *
 * Secrets (password, privateKey, passphrase) are sealed with
 * AES-256-GCM ([me.rerere.rikkahub.data.repository.SshSecretCodec]) before they reach this
 * table: the stored value is Base64(MAGIC || iv || ciphertext) under the device-bound
 * AndroidKeyStore key. Legacy plaintext rows keep working and are re-saved sealed by
 * [me.rerere.rikkahub.data.repository.SshHostRepository.reencryptPlaintextRows] at boot.
 */
@Entity(tableName = "ssh_hosts")
data class SshHostEntity(
    /** Display name; also the lookup key from the LLM. */
    @PrimaryKey val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
    val createdAtMs: Long,
)
