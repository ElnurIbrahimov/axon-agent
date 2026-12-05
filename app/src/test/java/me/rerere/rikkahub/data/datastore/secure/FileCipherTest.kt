package me.rerere.rikkahub.data.datastore.secure

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** 2026-10-03 security pass - [PrefsFileCipher] envelope + failure semantics. */
class FileCipherTest {

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun provider(key: SecretKey) = SecretKeyProvider { key }

    @Test
    fun `wrap then unwrap round-trips the payload`() {
        val key = newKey()
        val plain = "settings-ish payload with \u0000 inner bytes".toByteArray()
        val wrapped = PrefsFileCipher.wrap(plain, provider(key))

        assertTrue(PrefsFileCipher.isWrapped(wrapped))
        assertFalse(wrapped.contentEquals(plain))
        assertArrayEquals(plain, PrefsFileCipher.unwrap(wrapped, provider(key)))
    }

    @Test
    fun `legacy plaintext passes through unwrap unchanged`() {
        val plain = byteArrayOf(10, 20, 30, 40, 5)
        assertFalse(PrefsFileCipher.isWrapped(plain))
        assertArrayEquals(plain, PrefsFileCipher.unwrap(plain, provider(newKey())))
    }

    @Test
    fun `a bare magic prefix or empty byte array is not wrapped`() {
        assertFalse(PrefsFileCipher.isWrapped(PrefsFileCipher.MAGIC))
        assertFalse(PrefsFileCipher.isWrapped(byteArrayOf()))
        assertTrue(PrefsFileCipher.isWrapped(PrefsFileCipher.wrap(byteArrayOf(1), provider(newKey()))))
    }

    @Test
    fun `tampered ciphertext fails as undecryptable`() {
        val key = newKey()
        val wrapped = PrefsFileCipher.wrap("hello".toByteArray(), provider(key))
        wrapped[wrapped.size - 1] = (wrapped[wrapped.size - 1].toInt() + 1).toByte()
        try {
            PrefsFileCipher.unwrap(wrapped, provider(key))
            fail("expected UndecryptableStoreException")
        } catch (_: UndecryptableStoreException) {
            // expected - the failure contract is typed so the store layer can move it aside
        }
    }

    @Test
    fun `wrong key fails as undecryptable`() {
        val wrapped = PrefsFileCipher.wrap("hello".toByteArray(), provider(newKey()))
        try {
            PrefsFileCipher.unwrap(wrapped, provider(newKey()))
            fail("expected UndecryptableStoreException")
        } catch (_: UndecryptableStoreException) {
            // expected
        }
    }
}
