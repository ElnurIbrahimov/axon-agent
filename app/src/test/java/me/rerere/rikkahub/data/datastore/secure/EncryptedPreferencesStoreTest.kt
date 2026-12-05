package me.rerere.rikkahub.data.datastore.secure

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 2026-10-03 security pass - end-to-end store-level behavior of the encrypted preferences
 * DataStore over a real file-backed [encryptedPreferencesDataStoreAt], with a fake key
 * provider (unit tests have no AndroidKeyStore).
 */
class EncryptedPreferencesStoreTest {

    private val secretKey = stringPreferencesKey("web_password")

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun tmpFile(): File {
        val dir = Files.createTempDirectory("enc-prefs-test").toFile()
        dir.deleteOnExit()
        return File(dir, "settings.preferences_pb").also { it.deleteOnExit() }
    }

    private fun plainBytes(prefs: Preferences): ByteArray {
        val buf = Buffer()
        runBlocking { PreferencesSerializer.writeTo(prefs, buf) }
        return buf.readByteArray()
    }

    @Test
    fun `fresh store persists wrapped and contains no plaintext`() = runBlocking {
        val file = tmpFile()
        val key = newKey()
        val store = encryptedPreferencesDataStoreAt(file, SecretKeyProvider { key })

        store.edit { it[secretKey] = "hunter2-very-secret" }

        val bytes = file.readBytes()
        assertTrue("store file must carry the envelope", PrefsFileCipher.isWrapped(bytes))
        assertFalse(
            "plaintext secret must not survive at rest",
            bytes.toString(Charsets.ISO_8859_1).contains("hunter2-very-secret"),
        )
        assertEquals("hunter2-very-secret", store.data.first()[secretKey])
    }

    @Test
    fun `legacy plaintext store still reads and the migrator rewrites it wrapped`() = runBlocking {
        val file = tmpFile()
        file.parentFile?.mkdirs()
        file.writeBytes(plainBytes(preferencesOf(secretKey to "legacy-secret")))
        assertFalse(PrefsFileCipher.isWrapped(file.readBytes()))

        val store = encryptedPreferencesDataStoreAt(file, SecretKeyProvider { newKey() })
        assertEquals("legacy-secret", store.data.first()[secretKey])

        PreferencesEncryptionMigrator.migrateStoreEncryption(store)

        val after = file.readBytes()
        assertTrue("migrator must rewrap the file", PrefsFileCipher.isWrapped(after))
        assertFalse(after.toString(Charsets.ISO_8859_1).contains("legacy-secret"))
        assertEquals("legacy-secret", store.data.first()[secretKey])

        // Idempotent: the flag now rides in the store, a second run is a no-op.
        PreferencesEncryptionMigrator.migrateStoreEncryption(store)
        assertEquals("legacy-secret", store.data.first()[secretKey])
    }

    @Test
    fun `undecryptable store is moved aside and serves defaults`() = runBlocking {
        val file = tmpFile()
        file.parentFile?.mkdirs()
        // Wrapped under key A; opened with key B - the "lost keystore key" scenario.
        file.writeBytes(PrefsFileCodecWrapHelper.wrapWithFreshKey(plainBytes(preferencesOf(secretKey to "x"))))
        assertTrue(PrefsFileCipher.isWrapped(file.readBytes()))

        val store = encryptedPreferencesDataStoreAt(file, SecretKeyProvider { newKey() })
        val prefs = store.data.first()

        assertEquals(0, prefs.asMap().size)
        assertFalse("original must be renamed away", file.exists())
        val aside = file.parentFile!!.listFiles()!!.filter {
            it.name.startsWith("settings.preferences_pb.undecryptable-")
        }
        assertEquals(1, aside.size)
    }
}

private object PrefsFileCodecWrapHelper {
    fun wrapWithFreshKey(plain: ByteArray): ByteArray {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return PrefsFileCipher.wrap(plain, SecretKeyProvider { key })
    }
}
