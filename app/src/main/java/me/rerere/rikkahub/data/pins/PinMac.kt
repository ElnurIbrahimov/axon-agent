package me.rerere.rikkahub.data.pins

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity

private const val TAG = "PinMac"

/**
 * HMAC-SHA256 over a pin's fields, with a Keystore key (`axon_pin_mac_v1`) that never leaves the
 * phone. A row written by anything but [PinnedGrantRepository.create] on this phone (a restored
 * archive, a planted database, an edited row) fails [verify].
 *
 * Fails closed: [sign] returns null when the Keystore can't sign, so nothing is pinned.
 */
class PinMac(
    /** The key; tests pass an in-memory one since unit tests have no AndroidKeyStore. */
    private val keyFor: () -> SecretKey = { androidKeystoreHmacKey(KEY_ALIAS) },
) {
    fun sign(
        ownerKind: String,
        ownerId: String,
        kind: String,
        tool: String,
        argsCanonical: String?,
        contentHash: String,
    ): String? = try {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(keyFor())
        val fields = listOf(ownerKind, ownerId, kind, tool, argsCanonical, contentHash)
        // Each field length-prefixed, so no two different pins share an input.
        val input = fields.joinToString("") { field -> if (field == null) "-1:" else "${field.length}:$field" }
        Base64.getEncoder().encodeToString(mac.doFinal(input.toByteArray(StandardCharsets.UTF_8)))
    } catch (t: Throwable) {
        Log.w(TAG, "Keystore HMAC failed; no pin is made or used", t)
        null
    }

    /** True when [row]'s MAC is this phone's signature over its fields. */
    fun verify(row: PinnedGrantEntity): Boolean = check(row) == true

    /**
     * True: [row]'s MAC is this phone's signature. False: it is not (restored, planted, edited).
     * Null: the Keystore can't sign right now, so nobody can tell; the row is neither used nor
     * deleted.
     */
    fun check(row: PinnedGrantEntity): Boolean? {
        val expected = sign(row.ownerKind, row.ownerId, row.kind, row.tool, row.argsCanonical, row.contentHash)
            ?: return null
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            row.mac.toByteArray(StandardCharsets.UTF_8),
        )
    }

    companion object {
        const val KEY_ALIAS = "axon_pin_mac_v1"
        private const val ALGORITHM = "HmacSHA256"
    }
}

/** The AndroidKeyStore HMAC-SHA256 key under [alias], created on first use. */
internal fun androidKeystoreHmacKey(alias: String): SecretKey {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (ks.getKey(alias, null) as? SecretKey)?.let { return it }
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
    gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY).build())
    return gen.generateKey()
}
