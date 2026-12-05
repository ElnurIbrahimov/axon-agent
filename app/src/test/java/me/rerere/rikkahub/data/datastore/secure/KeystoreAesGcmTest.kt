package me.rerere.rikkahub.data.datastore.secure

import android.app.Application
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The shared Keystore AES-GCM helper (skill secrets, HTTP keys, the mail password): a value
 * round-trips under its own alias, another alias's key cannot open it, and with no Keystore
 * nothing is produced, so callers store nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeystoreAesGcmTest {

    // Unit tests have no AndroidKeyStore: one in-memory AES key per alias stands in for it.
    private val keys = mutableMapOf<String, SecretKey>()
    private val keyFor: (String) -> SecretKey = { alias ->
        keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    }

    @Test
    fun `a value round-trips under its alias`() {
        val crypto = KeystoreAesGcm("axon_test_v1", keyFor)

        val sealed = crypto.encrypt("ghp_secret_value")!!

        assertFalse(sealed.ciphertext.contains("ghp_secret_value"))
        assertEquals("ghp_secret_value", crypto.decrypt(sealed.ciphertext, sealed.iv))
    }

    @Test
    fun `a different alias cannot decrypt`() {
        val sealed = KeystoreAesGcm("axon_http_keys_v1", keyFor).encrypt("token")!!

        assertNull(KeystoreAesGcm("rikkahub_skill_secrets_v1", keyFor).decrypt(sealed.ciphertext, sealed.iv))
    }

    @Test
    fun `each encryption uses a fresh iv`() {
        val crypto = KeystoreAesGcm("axon_test_v1", keyFor)

        val a = crypto.encrypt("same")!!
        val b = crypto.encrypt("same")!!

        assertNotEquals(a.iv, b.iv)
        assertNotEquals(a.ciphertext, b.ciphertext)
    }

    @Test
    fun `a tampered value does not decrypt`() {
        val crypto = KeystoreAesGcm("axon_test_v1", keyFor)
        val sealed = crypto.encrypt("token")!!
        val bytes = java.util.Base64.getDecoder().decode(sealed.ciphertext)
        bytes[0] = (bytes[0].toInt() xor 1).toByte()

        assertNull(crypto.decrypt(java.util.Base64.getEncoder().encodeToString(bytes), sealed.iv))
    }

    @Test
    fun `a value sealed with associated data opens only with the same data`() {
        val crypto = KeystoreAesGcm("axon_test_v1", keyFor)
        val sealed = crypto.encrypt("token", aad = "github|api.github.com")!!

        assertEquals("token", crypto.decrypt(sealed.ciphertext, sealed.iv, aad = "github|api.github.com"))
        assertNull(crypto.decrypt(sealed.ciphertext, sealed.iv, aad = "github|evil.example"))
        assertNull(crypto.decrypt(sealed.ciphertext, sealed.iv))
    }

    @Test
    fun `no keystore means nothing is encrypted`() {
        val crypto = KeystoreAesGcm("axon_test_v1") { error("AndroidKeyStore unavailable") }

        assertNull(crypto.encrypt("token"))
        assertNull(crypto.decrypt("AAAA", "AAAA"))
    }
}
