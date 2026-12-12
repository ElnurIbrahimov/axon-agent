package me.rerere.rikkahub.skills.js

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import javax.crypto.KeyGenerator
import me.rerere.rikkahub.data.datastore.secure.KeystoreAesGcm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * How [SkillSecretsStore] names what it stores: one pref key per (skill, secret) with a `__`
 * separator, the IV under its own top-level prefix, and [SkillSecretsStore.list] decoding the keys
 * back, including data written by older builds (the IV under `skill_secret_iv_`). The real store
 * runs over real SharedPreferences, sealed with an in-memory key (unit tests have no
 * AndroidKeyStore). The old-format rows are written by hand, as an older build left them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SkillSecretsStoreNamingTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var crypto: KeystoreAesGcm
    private lateinit var store: SkillSecretsStore

    @Before
    fun setUp() {
        prefs = RuntimeEnvironment.getApplication().getSharedPreferences("skill_secrets_naming", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        crypto = KeystoreAesGcm("rikkahub_skill_secrets_v1") { key }
        store = SkillSecretsStore(prefs, crypto)
    }

    /** As a build before the IV namespace split stored it: the IV under `skill_secret_iv_`. */
    private fun storeOldFormat(skill: String, name: String, value: String) {
        val sealed = crypto.encrypt(value)!!
        prefs.edit()
            .putString("skill_secret_${skill}__$name", sealed.ciphertext)
            .putString("skill_secret_iv_${skill}__$name", sealed.iv)
            .commit()
    }

    @Test fun `a secret is stored under the skill and its name with a double-underscore separator`() {
        store.set("my-skill", "api_key", "k-1")
        assertEquals(setOf("skill_secret_my-skill__api_key", "skill_iv_my-skill__api_key"), prefs.all.keys)
        assertEquals(listOf("my-skill" to "api_key"), store.list())
        assertEquals("k-1", store.get("my-skill", "api_key"))
    }

    @Test fun `a single underscore in a name does not collide with the separator`() {
        store.set("api_key", "x", "first")
        store.set("api", "key_x", "second")
        assertEquals(setOf("api_key" to "x", "api" to "key_x"), store.list().toSet())
        assertEquals("first", store.get("api_key", "x"))
        assertEquals("second", store.get("api", "key_x"))
    }

    @Test fun `the iv is never stored under the secret prefix`() {
        store.set("foo", "bar", "v")
        val ivKeys = prefs.all.keys - "skill_secret_foo__bar"
        assertEquals(setOf("skill_iv_foo__bar"), ivKeys)
        assertFalse(ivKeys.single().startsWith("skill_secret_"))
    }

    @Test fun `a secret for a skill named iv_foo is listed and round-trips its name`() {
        // Its secret key, skill_secret_iv_foo__apikey, is shaped like an old-format IV.
        store.set("iv_foo", "apikey", "secret-1")
        assertEquals(listOf("iv_foo" to "apikey"), store.list())
        assertEquals("secret-1", store.get("iv_foo", "apikey"))
    }

    @Test fun `an old-format iv is not listed as a phantom secret and still opens its secret`() {
        storeOldFormat("weather", "owm_key", "owm-123")
        assertEquals(listOf("weather" to "owm_key"), store.list())
        assertEquals("owm-123", store.get("weather", "owm_key"))
    }

    @Test fun `an old-format secret for a skill named iv_foo survives next to its old-format iv`() {
        // skill_secret_iv_foo__apikey (the secret) and skill_secret_iv_iv_foo__apikey (its IV): the
        // IV is told apart by its sibling secret; the secret has no sibling and is kept.
        storeOldFormat("iv_foo", "apikey", "old-secret")
        assertEquals(listOf("iv_foo" to "apikey"), store.list())
        assertEquals("old-secret", store.get("iv_foo", "apikey"))
    }

    @Test fun `removing a skill's secrets takes every key shape with it and leaves the others`() {
        store.set("weather", "owm_key", "a")
        storeOldFormat("weather", "old_key", "b")
        store.set("notes", "token", "c")
        store.removeAllForSkill("weather")
        assertEquals(listOf("notes" to "token"), store.list())
        assertEquals(setOf("skill_secret_notes__token", "skill_iv_notes__token"), prefs.all.keys)
    }
}
