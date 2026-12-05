package me.rerere.rikkahub.data.datastore.secure

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 2026-10-03 security pass - file-level AES-256-GCM for the preferences DataStores.
 *
 * Envelope: [MAGIC] || iv(12 bytes) || ciphertext(+128-bit tag). Legacy plaintext files
 * (no MAGIC) pass through [unwrap] unchanged so an upgraded app can still read its
 * pre-upgrade data; [PreferencesEncryptionMigrator] then rewrites them wrapped.
 *
 * The key is device-bound (AndroidKeyStore, [AndroidKeystoreSecretKeyProvider]); losing it
 * - e.g. app data copied to new hardware without the keystore key - makes existing wrapped
 * files undecryptable. The store layer's failure contract is rename-aside + serve defaults
 * (see EncryptingOkioSerializer), never a bricked launch or a silently destroyed file.
 */
object PrefsFileCipher {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_LENGTH_BITS = 128
    internal const val IV_LENGTH = 12

    /** "RKHUB1\n" - versioned so a future format bump stays distinguishable. */
    internal val MAGIC = byteArrayOf(0x52, 0x4B, 0x48, 0x55, 0x42, 0x31, 0x0A)

    fun isWrapped(bytes: ByteArray): Boolean {
        if (bytes.size <= MAGIC.size) return false
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return false
        }
        return true
    }

    /** Wraps [plain] as MAGIC || iv || ciphertext. */
    fun wrap(plain: ByteArray, keyProvider: SecretKeyProvider): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.get())
        val ciphertext = cipher.doFinal(plain)
        return MAGIC + cipher.iv + ciphertext
    }

    /**
     * Unwraps [bytes] when wrapped; returns [bytes] unchanged when it is legacy plaintext.
     * Throws [UndecryptableStoreException] when the MAGIC is present but decryption fails
     * (wrong/lost key, or bit rot) - callers must treat that as "move aside, serve defaults" -
     * and [StoreUnavailableException] when the keystore fails, which must leave the file alone.
     */
    fun unwrap(bytes: ByteArray, keyProvider: SecretKeyProvider): ByteArray {
        if (!isWrapped(bytes)) return bytes
        if (bytes.size < MAGIC.size + IV_LENGTH) {
            // A truncated header used to throw IndexOutOfBoundsException out of
            // copyOfRange, escaping the store's rename-aside contract: the encrypted settings
            // store then crashed at first access instead of degrading to defaults.
            throw UndecryptableStoreException(
                IllegalArgumentException("wrapped store is truncated (${bytes.size} bytes)")
            )
        }
        val iv = bytes.copyOfRange(MAGIC.size, MAGIC.size + IV_LENGTH)
        val ciphertext = bytes.copyOfRange(MAGIC.size + IV_LENGTH, bytes.size)
        // Only a failed integrity check or a key that is really gone means "never readable".
        // Anything else - the keystore busy or not ready yet - may pass: report it as
        // unavailable, so the store is neither moved aside nor overwritten, and read it later.
        val key = try {
            keyProvider.existing()
        } catch (e: Exception) {
            throw StoreUnavailableException(e)
        } ?: throw UndecryptableStoreException(IllegalStateException("the store's key no longer exists"))
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw UndecryptableStoreException(e)
        } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
            throw UndecryptableStoreException(e)
        } catch (e: Exception) {
            throw StoreUnavailableException(e)
        }
    }
}

class UndecryptableStoreException(cause: Throwable) :
    Exception("preferences store could not be decrypted", cause)

/** The store could not be read right now (keystore error); nothing about it is lost. */
class StoreUnavailableException(cause: Throwable) :
    java.io.IOException("preferences store is temporarily unreadable", cause)

/** Injectable seam so JVM unit tests never need AndroidKeyStore (which unit tests lack). */
fun interface SecretKeyProvider {
    /** The key, created on first use. Encryption only. */
    fun get(): SecretKey

    /**
     * The key if it already exists, else null; never creates one. Decryption uses this: a key
     * made up while reading could never open what the lost key encrypted.
     */
    fun existing(): SecretKey? = get()
}

/**
 * Production key: one AES-256-GCM key in the AndroidKeyStore, device-bound and
 * non-exportable. No user-auth requirement so an unattended boot (cron, boot receiver)
 * can read settings without a credential prompt.
 */
object AndroidKeystoreSecretKeyProvider : SecretKeyProvider {
    private const val KEYSTORE = "AndroidKeyStore"
    internal const val ALIAS = "rikkahub.prefs.v1"

    @Synchronized
    override fun existing(): SecretKey? {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        return keyStore.getKey(ALIAS, null) as? SecretKey
    }

    @Synchronized
    override fun get(): SecretKey {
        existing()?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }
}
