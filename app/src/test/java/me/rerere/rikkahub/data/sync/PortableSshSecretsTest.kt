package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.db.entity.SshHostEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Saved SSH secrets are sealed with this phone's keystore key, so a restore elsewhere got
 * values nothing could open. The backup now carries them opened, and the next launch re-seals
 * them with the local key.
 */
class PortableSshSecretsTest {

    private fun host(name: String, password: String? = null, key: String? = null) =
        SshHostEntity(name = name, host = "10.0.0.2", user = "pi", password = password, privateKey = key, createdAtMs = 1L)

    @Test
    fun `the snapshot carries opened secrets and skips hosts with none`() {
        val snapshot = PortableCredentials.sshSnapshot(
            listOf(host("pi", password = "sealed:pw"), host("nas", key = "sealed:key"), host("plain")),
            open = { it?.removePrefix("sealed:") },
        )
        assertEquals(
            listOf(
                PortableCredentials.SshSecret("pi", password = "pw"),
                PortableCredentials.SshSecret("nas", privateKey = "key"),
            ),
            snapshot.hosts,
        )
    }

    @Test
    fun `a restored host gets its secrets re-sealed and keeps fields the snapshot lacks`() {
        val restored = host("pi", password = "unopenable", key = "old-key")
        val healed = PortableCredentials.withSecrets(
            restored,
            PortableCredentials.SshSecret("pi", password = "pw"),
            seal = { "local:$it" },
        )
        assertEquals("local:pw", healed.password)
        assertEquals("old-key", healed.privateKey)
    }

    @Test
    fun `the ssh snapshot is an allowed restore entry`() {
        assertTrue(isPortableCredentialEntry(PortableCredentials.SSH_ENTRY))
    }
}
