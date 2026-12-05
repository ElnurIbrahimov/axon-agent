package me.rerere.rikkahub.data.datastore.secure

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val TAG = "KeystoreAesGcm"

/**
 * AES-256-GCM under one AndroidKeyStore key per [alias] (device-bound, non-exportable), with a
 * fresh IV per value. Shared by the stores that keep his secrets on the phone: skill secrets
 * (`rikkahub_skill_secrets_v1`), HTTP keys (`axon_http_keys_v1`) and the mail password.
 *
 * Fails closed: [encrypt] returns null when the Keystore cannot encrypt, so a caller stores
 * nothing rather than a readable fallback. [decrypt] returns null for a value it cannot open
 * (another alias's key, a lost key, tampering). Values are Base64 (standard alphabet, padded,
 * no line breaks: the same text android.util.Base64 NO_WRAP wrote before this was shared).
 */
class KeystoreAesGcm(
    val alias: String,
    /** The key for an alias; tests pass an in-memory key since unit tests have no AndroidKeyStore. */
    private val keyFor: (String) -> SecretKey = ::androidKeystoreAesKey,
) {
    /** One sealed value: Base64 ciphertext (with its GCM tag) and Base64 IV. */
    data class Sealed(val ciphertext: String, val iv: String)

    /**
     * [aad], when given, is authenticated with the value (GCM associated data): [decrypt] then
     * opens it only with the same [aad], so a value can be bound to what it belongs to.
     */
    fun encrypt(plain: String, aad: String? = null): Sealed? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyFor(alias))
        aad?.let { cipher.updateAAD(it.toByteArray(StandardCharsets.UTF_8)) }
        val ciphertext = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        Sealed(encode(ciphertext), encode(cipher.iv))
    } catch (t: Throwable) {
        // Fail closed: the caller surfaces the refusal instead of trusting a false success.
        Log.w(TAG, "Keystore-backed encrypt failed for $alias; nothing stored", t)
        null
    }

    /** Null when the value can't be opened: another key, tampering, or different [aad]. */
    fun decrypt(ciphertext: String, iv: String, aad: String? = null): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyFor(alias), GCMParameterSpec(GCM_TAG_BITS, decode(iv)))
        aad?.let { cipher.updateAAD(it.toByteArray(StandardCharsets.UTF_8)) }
        String(cipher.doFinal(decode(ciphertext)), StandardCharsets.UTF_8)
    } catch (t: Throwable) {
        Log.w(TAG, "Decrypt failed for $alias", t)
        null
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decode(s: String): ByteArray = Base64.getDecoder().decode(s)

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}

/** The AndroidKeyStore AES-256-GCM key under [alias], created on first use. */
internal fun androidKeystoreAesKey(alias: String): SecretKey {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (ks.getKey(alias, null) as? SecretKey)?.let { return it }
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    gen.init(
        KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
    )
    return gen.generateKey()
}
