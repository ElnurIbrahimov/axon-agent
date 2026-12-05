package me.rerere.rikkahub.data.repository

import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 2026-10-11 L10-02 - saved SSH credentials are sealed at rest (column-level
 * AES-256-GCM via the prefs-store envelope) and legacy plaintext rows keep working until
 * the boot sweep re-saves them.
 */
class SshSecretCodecTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val keyProvider = SecretKeyProvider { key }
    private val otherKeyProvider = SecretKeyProvider {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    @Test
    fun `seal and open round-trip`() {
        val sealed = SshSecretCodec.seal("hunter2", keyProvider)!!
        assertNotEquals("hunter2", sealed)
        assertTrue(SshSecretCodec.isSealed(sealed))
        assertEquals("hunter2", SshSecretCodec.open(sealed, keyProvider))
    }

    @Test
    fun `null and empty values pass through`() {
        assertNull(SshSecretCodec.seal(null, keyProvider))
        assertEquals("", SshSecretCodec.seal("", keyProvider))
        assertNull(SshSecretCodec.open(null, keyProvider))
        assertEquals("", SshSecretCodec.open("", keyProvider))
    }

    @Test
    fun `legacy plaintext values pass through open unchanged`() {
        assertEquals("plain-not-base64!", SshSecretCodec.open("plain-not-base64!", keyProvider))
        // Valid Base64 that is NOT a wrapped envelope is still legacy plaintext.
        assertEquals("aGVsbG8=", SshSecretCodec.open("aGVsbG8=", keyProvider))
        assertTrue(!SshSecretCodec.isSealed("aGVsbG8="))
    }

    @Test
    fun `seal is idempotent`() {
        val sealed = SshSecretCodec.seal("pw", keyProvider)!!
        assertEquals(sealed, SshSecretCodec.seal(sealed, keyProvider))
    }

    @Test
    fun `a different key cannot open a sealed value`() {
        val sealed = SshSecretCodec.seal("pw", keyProvider)!!
        assertNull(SshSecretCodec.open(sealed, otherKeyProvider))
    }

    @Test
    fun `repository seals on write and opens on read`() = runBlocking {
        val dao = FakeDao()
        val repo = SshHostRepository(dao, keyProvider)
        repo.upsert(
            SshHostEntity(
                name = "box", host = "10.0.0.5", user = "me",
                password = "pw", privateKey = null, passphrase = "pp", createdAtMs = 1,
            ),
        )
        val stored = dao.rows["box"]!!
        assertTrue(SshSecretCodec.isSealed(stored.password!!))
        assertTrue(SshSecretCodec.isSealed(stored.passphrase!!))
        assertNull(stored.privateKey)
        val read = repo.getByName("box")!!
        assertEquals("pw", read.password)
        assertEquals("pp", read.passphrase)
    }

    @Test
    fun `boot sweep seals legacy plaintext rows once`() = runBlocking {
        val dao = FakeDao()
        val repo = SshHostRepository(dao, keyProvider)
        dao.rows["legacy"] = SshHostEntity(
            name = "legacy", host = "h", user = "u", password = "plainpw", createdAtMs = 1,
        )
        dao.rows["sealed"] = SshHostEntity(
            name = "sealed", host = "h", user = "u",
            password = SshSecretCodec.seal("already", keyProvider), createdAtMs = 2,
        )
        assertEquals(1, repo.reencryptPlaintextRows())
        assertTrue(SshSecretCodec.isSealed(dao.rows["legacy"]!!.password!!))
        // Idempotent: the second sweep has nothing left to do.
        assertEquals(0, repo.reencryptPlaintextRows())
        // Consumers still see plaintext through the repository.
        assertEquals("plainpw", repo.getByName("legacy")!!.password)
    }

    private class FakeDao : SshHostDao {
        val rows = linkedMapOf<String, SshHostEntity>()
        override suspend fun getAll(): List<SshHostEntity> = rows.values.toList()
        override suspend fun getByName(name: String): SshHostEntity? = rows[name]
        override suspend fun upsert(host: SshHostEntity) {
            rows[host.name] = host
        }

        override suspend fun delete(host: SshHostEntity) {
            rows.remove(host.name)
        }

        override suspend fun deleteByName(name: String) {
            rows.remove(name)
        }
    }
}
