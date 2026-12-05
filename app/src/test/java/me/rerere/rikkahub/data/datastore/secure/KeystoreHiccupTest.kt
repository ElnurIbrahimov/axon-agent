package me.rerere.rikkahub.data.datastore.secure

import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Any failure while decrypting an encrypted preferences store - including a passing keystore
 * error, e.g. right after boot - counted as "undecryptable": the store was moved aside and the
 * app ran on defaults. The key provider also created a fresh key when none was found, so a read
 * could never find the old one again. A store is now moved aside only for a failed integrity
 * check or a key that is really gone, never re-keyed by a read, and a moved-aside store comes
 * back once its key works and nothing replaced it.
 */
class KeystoreHiccupTest {

    private val token = stringPreferencesKey("token")

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun wrapped(key: SecretKey): ByteArray = runBlocking {
        Buffer().also { EncryptingOkioSerializer(PreferencesSerializer, SecretKeyProvider { key }).writeTo(preferencesOf(token to "kept"), it) }
            .readByteArray()
    }

    private class Provider(
        private val existingKey: () -> SecretKey?,
    ) : SecretKeyProvider {
        var created = 0
        override fun get(): SecretKey {
            created++
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
        override fun existing(): SecretKey? = existingKey()
    }

    @Test
    fun `a passing keystore error does not set the store aside`() {
        var setAside = false
        val serializer = EncryptingOkioSerializer(
            PreferencesSerializer,
            Provider { throw ProviderException("Keystore operation failed") },
        ) { setAside = true }

        assertThrows(IOException::class.java) {
            runBlocking { serializer.readFrom(Buffer().apply { write(wrapped(newKey())) }) }
        }
        assertFalse("a keystore hiccup must not move the store aside", setAside)
    }

    @Test
    fun `a missing key sets the store aside without creating a new one`() = runBlocking {
        var setAside = false
        val provider = Provider { null }
        val serializer = EncryptingOkioSerializer(PreferencesSerializer, provider) { setAside = true }

        serializer.readFrom(Buffer().apply { write(wrapped(newKey())) })

        assertTrue(setAside)
        assertEquals("reading must never create a key", 0, provider.created)
    }

    @Test
    fun `a set-aside store comes back when its key works and nothing replaced it`() = runBlocking {
        val dir = Files.createTempDirectory("hiccup").toFile()
        try {
            val key = newKey()
            val file = File(dir, "settings.preferences_pb")
            File(dir, "settings.preferences_pb.undecryptable-1700000000000").writeBytes(wrapped(key))

            val store = encryptedPreferencesDataStoreAt(file, SecretKeyProvider { key })

            assertEquals("kept", store.data.first()[token])
        } finally {
            dir.deleteRecursively()
        }
    }
}
