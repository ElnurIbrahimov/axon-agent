package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.datastore.secure.AndroidKeystoreSecretKeyProvider
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity

/**
 * The repository is the encryption boundary for saved SSH
 * credentials: secret columns are sealed on write and opened on read, so every consumer
 * (tools, settings UI, exec paths) keeps seeing plaintext while Room holds ciphertext.
 * Legacy plaintext rows keep working; [reencryptPlaintextRows] re-saves them sealed.
 */
class SshHostRepository(
    private val dao: SshHostDao,
    private val keyProvider: SecretKeyProvider = AndroidKeystoreSecretKeyProvider,
) {
    suspend fun getAll(): List<SshHostEntity> = dao.getAll().map { openSecrets(it) }
    suspend fun getByName(name: String): SshHostEntity? = dao.getByName(name)?.let { openSecrets(it) }

    /**
     * Like [getByName], for an edit that writes the secrets back: a secret that is sealed but
     * can't be opened right now (a Keystore failure) throws [SshSecretsUnavailableException]
     * instead of reading as "none", which the write would turn into a deleted secret.
     *
     * Only the secrets the edit keeps ([kept]) must open: one he retypes or removes is replaced
     * without being read, so a secret that will never open again (a reset Keystore) can still
     * be replaced. Those come back as null.
     */
    suspend fun getForEdit(name: String, kept: Set<SshSecretField> = SshSecretField.entries.toSet()): SshHostEntity? {
        val row = dao.getByName(name) ?: return null
        val opened = openSecrets(row)
        val unopenable = listOf(
            Triple(SshSecretField.PASSWORD, row.password, opened.password),
            Triple(SshSecretField.PRIVATE_KEY, row.privateKey, opened.privateKey),
            Triple(SshSecretField.PASSPHRASE, row.passphrase, opened.passphrase),
        ).any { (field, stored, open) -> field in kept && !stored.isNullOrEmpty() && open == null }
        if (unopenable) throw SshSecretsUnavailableException(name)
        return opened
    }

    suspend fun upsert(host: SshHostEntity) = dao.upsert(sealSecrets(host))
    suspend fun deleteByName(name: String) = dao.deleteByName(name)

    /**
     * One-time boot sweep: re-save rows whose secret columns are still plaintext, so
     * existing installs stop carrying cleartext credentials in Room. Returns the number
     * of rows re-saved. Idempotent - sealed rows are skipped.
     */
    suspend fun reencryptPlaintextRows(): Int {
        var migrated = 0
        for (row in dao.getAll()) {
            val needsSeal = listOf(row.password, row.privateKey, row.passphrase)
                .any { !it.isNullOrEmpty() && !SshSecretCodec.isSealed(it) }
            if (needsSeal) {
                dao.upsert(sealSecrets(row))
                migrated++
            }
        }
        return migrated
    }

    private fun sealSecrets(host: SshHostEntity) = host.copy(
        password = SshSecretCodec.seal(host.password, keyProvider),
        privateKey = SshSecretCodec.seal(host.privateKey, keyProvider),
        passphrase = SshSecretCodec.seal(host.passphrase, keyProvider),
    )

    private fun openSecrets(host: SshHostEntity) = host.copy(
        password = SshSecretCodec.open(host.password, keyProvider),
        privateKey = SshSecretCodec.open(host.privateKey, keyProvider),
        passphrase = SshSecretCodec.open(host.passphrase, keyProvider),
    )
}

enum class SshSecretField { PASSWORD, PRIVATE_KEY, PASSPHRASE }

/** A saved host's secret is sealed but this phone can't open it right now. */
class SshSecretsUnavailableException(name: String) : Exception("saved secrets of '$name' can't be opened right now")
