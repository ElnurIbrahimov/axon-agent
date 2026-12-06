package me.rerere.rikkahub.data.sync

import android.app.Application
import android.content.Context
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.secure.KeystoreAesGcm
import me.rerere.rikkahub.skills.js.SkillSecretsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

/**
 * Skill secrets (the API keys typed on a skill's page) ride a backup made with credentials:
 * exported opened, then re-sealed under the new phone's own key on the next launch. A secret the
 * phone already opens is never replaced by the backup's older copy, a secret whose skill is not
 * installed is left out and named (never its value), and a Keystore refusal keeps the snapshot
 * for the next launch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PortableSkillSecretsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** A store on its own prefs file, sealed with [key] (one key per phone). */
    private fun store(prefsName: String, key: SecretKey): SkillSecretsStore {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return SkillSecretsStore(prefs, KeystoreAesGcm("rikkahub_skill_secrets_v1") { key })
    }

    /** Export, then the JSON the archive carries, then what the next launch reads back. */
    private fun throughArchive(snapshot: PortableCredentials.SkillSecretsSnapshot): PortableCredentials.SkillSecretsSnapshot =
        json.decodeFromString(
            PortableCredentials.SkillSecretsSnapshot.serializer(),
            json.encodeToString(PortableCredentials.SkillSecretsSnapshot.serializer(), snapshot),
        )

    @Test
    fun `a skill secret comes back after a reinstall, sealed under the new phone's key`() {
        val oldPhone = store("old_phone", newKey())
        assertTrue(oldPhone.set("weather-dana", "api_key", "dana-weather-0123456789"))
        assertTrue(oldPhone.set("notes-sam", "token", "sam-notes-token-42"))

        val snapshot = PortableCredentials.skillSecretsSnapshot(oldPhone)
        assertFalse("a secret is never printed", snapshot.secrets.joinToString().contains("dana-weather"))

        val newPhone = store("new_phone", newKey())
        val result = PortableCredentials.applySkillSecrets(throughArchive(snapshot), newPhone) { true }

        assertFalse(result.refused)
        assertTrue(result.missingSkill.isEmpty())
        assertEquals("dana-weather-0123456789", newPhone.get("weather-dana", "api_key"))
        assertEquals("sam-notes-token-42", newPhone.get("notes-sam", "token"))
    }

    @Test
    fun `a secret this phone cannot open is left out of the export`() {
        val prefsName = "rekeyed_phone"
        val sealedEarlier = store(prefsName, newKey())
        assertTrue(sealedEarlier.set("weather-dana", "api_key", "dana-weather-0123456789"))
        // Same prefs file, but the Keystore key that sealed it is gone.
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val keyLost = SkillSecretsStore(prefs, KeystoreAesGcm("rikkahub_skill_secrets_v1") { newKey() })

        assertTrue(PortableCredentials.skillSecretsSnapshot(keyLost).secrets.isEmpty())
    }

    @Test
    fun `a secret the phone already opens is never replaced by the backup's older one`() {
        val backup = PortableCredentials.SkillSecretsSnapshot(
            listOf(PortableCredentials.SkillSecret("weather-dana", "api_key", "leonie-old-key-0001")),
        )
        val samePhone = store("same_phone", newKey())
        assertTrue(samePhone.set("weather-dana", "api_key", "leonie-new-key-0002"))

        val result = PortableCredentials.applySkillSecrets(throughArchive(backup), samePhone) { true }

        assertFalse(result.refused)
        assertEquals("the newer key stays", "leonie-new-key-0002", samePhone.get("weather-dana", "api_key"))
    }

    @Test
    fun `a secret whose skill is not installed is left out and named, never its value`() {
        val backup = PortableCredentials.SkillSecretsSnapshot(
            listOf(
                PortableCredentials.SkillSecret("weather-dana", "api_key", "dana-weather-0123456789"),
                PortableCredentials.SkillSecret("translator-sam", "token", "sam-translator-secret"),
            ),
        )
        val newPhone = store("partly_installed", newKey())

        val result = PortableCredentials.applySkillSecrets(backup, newPhone) { skill -> skill == "weather-dana" }

        assertFalse(result.refused)
        assertEquals(listOf("translator-sam/token"), result.missingSkill)
        assertFalse(result.toString().contains("sam-translator-secret"))
        assertNull("no orphan for a later install of that name to inherit", newPhone.get("translator-sam", "token"))
        assertEquals("dana-weather-0123456789", newPhone.get("weather-dana", "api_key"))
    }

    @Test
    fun `a keystore refusal keeps the snapshot, and the retry finishes the rest`() {
        val backup = PortableCredentials.SkillSecretsSnapshot(
            listOf(PortableCredentials.SkillSecret("weather-dana", "api_key", "dana-weather-0123456789")),
        )
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("refusing_phone", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val refusing = SkillSecretsStore(prefs, KeystoreAesGcm("rikkahub_skill_secrets_v1") { error("AndroidKeyStore unavailable") })

        val first = PortableCredentials.applySkillSecrets(backup, refusing) { true }
        assertTrue("nothing sealed: keep the snapshot and try again", first.refused)

        val key = newKey()
        val working = SkillSecretsStore(prefs, KeystoreAesGcm("rikkahub_skill_secrets_v1") { key })
        val retry = PortableCredentials.applySkillSecrets(backup, working) { true }
        assertFalse(retry.refused)
        assertEquals("dana-weather-0123456789", working.get("weather-dana", "api_key"))
    }

    @Test
    fun `a trusted restore installs the snapshot and an untrusted one drops it`() {
        assertEquals("portable-datastore/skill_secrets.json", PortableCredentials.SKILL_SECRETS_ENTRY)
        assertTrue("a trusted restore installs it for the next launch", isPortableCredentialEntry(PortableCredentials.SKILL_SECRETS_ENTRY))
        assertTrue("an untrusted (WebDAV/S3) restore drops it", untrustedArchiveDrops(PortableCredentials.SKILL_SECRETS_ENTRY))
    }
}
