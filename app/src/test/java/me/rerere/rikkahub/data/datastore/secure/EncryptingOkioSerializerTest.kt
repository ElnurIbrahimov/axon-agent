package me.rerere.rikkahub.data.datastore.secure

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** 2026-10-03 security pass - [EncryptingOkioSerializer] over the real PreferencesSerializer. */
class EncryptingOkioSerializerTest {

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun provider(key: SecretKey) = SecretKeyProvider { key }

    private val secretKey = stringPreferencesKey("token")
    private val prefs: Preferences = preferencesOf(secretKey to "hunter2-super-secret")

    private fun serializePlain(value: Preferences): ByteArray {
        val buf = Buffer()
        runBlocking { PreferencesSerializer.writeTo(value, buf) }
        return buf.readByteArray()
    }

    @Test
    fun `written bytes are wrapped and contain no plaintext`() = runBlocking {
        val ser = EncryptingOkioSerializer(PreferencesSerializer, provider(newKey()))
        val sink = Buffer()
        ser.writeTo(prefs, sink)
        val bytes = sink.readByteArray()

        assertTrue("store must be wrapped", PrefsFileCipher.isWrapped(bytes))
        val asText = bytes.toString(Charsets.ISO_8859_1)
        assertTrue("plaintext secret must not survive at rest", !asText.contains("hunter2-super-secret"))
    }

    @Test
    fun `wrapped bytes read back to the same preferences`() = runBlocking {
        val p = provider(newKey())
        val ser = EncryptingOkioSerializer(PreferencesSerializer, p)
        val sink = Buffer()
        ser.writeTo(prefs, sink)

        val read = ser.readFrom(Buffer().apply { write(sink.readByteArray()) })
        assertEquals("hunter2-super-secret", read[secretKey])
    }

    @Test
    fun `legacy plaintext bytes still read (upgrade path)`() = runBlocking {
        val ser = EncryptingOkioSerializer(PreferencesSerializer, provider(newKey()))
        val read = ser.readFrom(Buffer().apply { write(serializePlain(prefs)) })
        assertEquals("hunter2-super-secret", read[secretKey])
    }

    @Test
    fun `undecryptable bytes serve the default value and fire the callback`() = runBlocking {
        var fired = false
        val writer = EncryptingOkioSerializer(PreferencesSerializer, provider(newKey()))
        val sink = Buffer()
        writer.writeTo(prefs, sink)

        val reader = EncryptingOkioSerializer(
            PreferencesSerializer,
            provider(newKey()),
            onUndecryptable = { fired = true },
        )
        val read = reader.readFrom(Buffer().apply { write(sink.readByteArray()) })

        assertEquals(0, read.asMap().size)
        assertTrue("onUndecryptable must fire", fired)
    }

    @Test
    fun `empty source yields the default value`() = runBlocking {
        val ser = EncryptingOkioSerializer(PreferencesSerializer, provider(newKey()))
        assertEquals(0, ser.readFrom(Buffer()).asMap().size)
    }
}
