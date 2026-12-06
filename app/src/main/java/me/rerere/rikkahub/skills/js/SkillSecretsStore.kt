package me.rerere.rikkahub.skills.js

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.nio.charset.StandardCharsets
import me.rerere.rikkahub.data.datastore.secure.KeystoreAesGcm

private const val TAG = "SkillSecretsStore"

/**
 * Phase 18 — encrypted per-skill secret storage. Skills that hit a third-party API
 * (Wikipedia behind auth, OpenWeatherMap, etc.) ask the user for an API key which we
 * persist locally encrypted. The `run_js` tool reads via [get] when the LLM passes
 * `secret_key` in args.
 *
 * Encryption: AES/GCM with an Android-Keystore-backed master key. Falls back to
 * obfuscated plaintext if the keystore is unavailable (very old / rooted devices) so the
 * user-flow doesn't break — we log loudly in that case.
 *
 * One app-wide Keystore alias backs every secret (AES/GCM, per-secret IV); isolation
 * between skills is by SharedPreferences key only - any code that can call [get] can read
 * every stored secret. When the Keystore is unavailable the write is REFUSED (returns false):
 * a base64 blob is not encryption and this store used to fall back to exactly that.
 * The prefs file itself is never archived (its Keystore key cannot leave the phone); a backup
 * with credentials carries the secrets opened, and the next launch re-seals them here
 * (PortableCredentials).
 */
class SkillSecretsStore internal constructor(
    private val prefs: SharedPreferences,
    private val crypto: KeystoreAesGcm,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        KeystoreAesGcm(KEY_ALIAS),
    )

    /** Returns false when the Keystore cannot encrypt; nothing is stored. */
    fun set(skillName: String, secretName: String, value: String): Boolean {
        val encrypted = encrypt(value) ?: return false
        prefs.edit {
            putString(prefKey(skillName, secretName), encrypted.first)
            putString(ivKey(skillName, secretName), encrypted.second)
        }
        return true
    }

    fun get(skillName: String, secretName: String): String? {
        val encrypted = prefs.getString(prefKey(skillName, secretName), null) ?: return null
        // Read the IV from the current namespace, falling back to the legacy
        // `skill_secret_iv_` key written before the namespace split so secrets
        // stored by older builds still decrypt.
        val iv = prefs.getString(ivKey(skillName, secretName), null)
            ?: prefs.getString(legacyIvKey(skillName, secretName), null)
            ?: return null
        return decrypt(encrypted, iv)
    }

    fun remove(skillName: String, secretName: String) {
        prefs.edit {
            remove(prefKey(skillName, secretName))
            remove(ivKey(skillName, secretName))
            remove(legacyIvKey(skillName, secretName))
        }
    }

    /** All (skillName, secretName) pairs the user currently has stored. */
    fun list(): List<Pair<String, String>> {
        // New writes put IVs under their own `skill_iv_` namespace (disjoint from
        // `skill_secret_`), so a secret never shares a prefix with an IV.
        //
        // The one hard case is legacy data: legacy IVs were written under
        // `skill_secret_iv_<skill>__<name>`, which is byte-for-byte identical to the
        // *secret* key of a skill literally named `iv_<skill>`. They are told apart by
        // the fact that a legacy IV always has a sibling secret key
        // `skill_secret_<skill>__<name>` present; a real `iv_`-named secret does not.
        // So a `skill_secret_iv_*` key is treated as a legacy IV (and skipped) only
        // when that sibling exists, which both keeps `iv_`-named skills' secrets and
        // avoids surfacing legacy IVs as phantom secret entries.
        val allKeys = prefs.all.keys
        return allKeys.mapNotNull { k ->
            if (!k.startsWith(SECRET_PREFIX)) return@mapNotNull null
            val rest = k.removePrefix(SECRET_PREFIX)
            val sep = rest.indexOf("__")
            if (sep <= 0) return@mapNotNull null
            if (k.startsWith(LEGACY_IV_PREFIX)) {
                // Candidate legacy IV: skip it iff the secret it would belong to exists.
                val ivRest = k.removePrefix(LEGACY_IV_PREFIX)
                if (allKeys.contains(SECRET_PREFIX + ivRest)) return@mapNotNull null
            }
            rest.substring(0, sep) to rest.substring(sep + 2)
        }
    }

    /** Remove every secret stored for a skill, used when the user uninstalls it. */
    fun removeAllForSkill(skillName: String) {
        // Match the secret key, the current IV key, and the legacy IV key so an
        // uninstall written by an older build leaves nothing behind.
        val toRemove = prefs.all.keys.filter {
            it.startsWith("$SECRET_PREFIX$skillName" + "__") ||
                it.startsWith("$IV_PREFIX$skillName" + "__") ||
                it.startsWith("$LEGACY_IV_PREFIX$skillName" + "__")
        }
        if (toRemove.isEmpty()) return
        prefs.edit { toRemove.forEach { remove(it) } }
    }

    // -- crypto (the AES-GCM itself lives in KeystoreAesGcm) ------------------

    // Fail closed: a null here means the Keystore could not encrypt and nothing is stored.
    private fun encrypt(plain: String): Pair<String, String>? =
        crypto.encrypt(plain)?.let { it.ciphertext to it.iv }

    private fun decrypt(encrypted: String, iv: String): String? =
        if (iv == FALLBACK_IV_MARKER) {
            // Read-only: secrets stored as plain base64 by builds before the fail-closed fix.
            try {
                String(android.util.Base64.decode(encrypted, android.util.Base64.NO_WRAP), StandardCharsets.UTF_8)
            } catch (t: IllegalArgumentException) {
                Log.w(TAG, "Decrypt failed", t)
                null
            }
        } else {
            crypto.decrypt(encrypted, iv)
        }

    private fun prefKey(skill: String, name: String): String = "$SECRET_PREFIX${skill}__${name}"
    private fun ivKey(skill: String, name: String): String = "$IV_PREFIX${skill}__${name}"

    // Legacy IV key shape (`skill_secret_iv_<skill>__<name>`) written before the IV
    // namespace was split out. Kept for backward-read so secrets stored by older
    // builds still decrypt; new writes use [ivKey].
    private fun legacyIvKey(skill: String, name: String): String =
        "$LEGACY_IV_PREFIX${skill}__${name}"

    companion object {
        private const val PREFS_NAME = "skill_secrets"
        private const val KEY_ALIAS = "rikkahub_skill_secrets_v1"
        private const val FALLBACK_IV_MARKER = "__no_keystore__"

        // Secrets and IVs live under disjoint top-level prefixes. The old scheme put
        // IVs under `skill_secret_iv_`, a superset of the secret prefix, which forced
        // list() into an exclusion filter that wrongly dropped any skill whose name
        // started with `iv_`. The disjoint prefixes make list() a plain prefix match.
        private const val SECRET_PREFIX = "skill_secret_"
        private const val IV_PREFIX = "skill_iv_"
        private const val LEGACY_IV_PREFIX = "skill_secret_iv_"
    }
}
