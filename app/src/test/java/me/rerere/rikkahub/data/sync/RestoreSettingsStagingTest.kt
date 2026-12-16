package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretRedaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

/**
 * How a restore stages the archive's settings for the next start:
 *  - one unreadable field no longer aborts the whole restore: the chats still restore and the
 *    settings problem is reported;
 *  - the staged file is sealed like the credential snapshots, never the keys in plaintext;
 *  - a masked (credentials-less) archive is never merged with the placeholder an unreadable
 *    store serves, which would have blanked every key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreSettingsStagingTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val keys = SecretKeyProvider { key }
    private val seal: (ByteArray) -> ByteArray = { PrefsFileCipher.wrap(it, keys) }

    private val liveProvider = ProviderSetting.OpenAI(name = "openai", apiKey = "sk-live-4242")
    private val live = Settings(providers = listOf(liveProvider))

    @Test
    fun `an unreadable settings field leaves the settings out and says why, without throwing`() {
        val staging = temp.newFolder()
        val document = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(Settings.serializer(), live)).jsonObject
        val fromNewerBuild = JsonObject(document + ("providers" to JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("from-a-newer-build")))))))
        File(staging, "secrets.json").writeText(fromNewerBuild.toString())

        val problem = stagePendingSettings(staging, JsonInstant, archiveHasManifest = true, live = live, seal = seal)

        assertNotNull("the settings problem is reported", problem)
        assertFalse("nothing half-staged", File(staging, "settings.json").exists())
        assertFalse("the plaintext document never outlives the call", File(staging, "secrets.json").exists())
    }

    @Test
    fun `the staged settings are sealed and open back to the archive's settings`() {
        val staging = temp.newFolder()
        File(staging, "secrets.json").writeText(JsonInstant.encodeToString(Settings.serializer(), live))

        assertNull(stagePendingSettings(staging, JsonInstant, archiveHasManifest = true, live = live, seal = seal))

        val staged = File(staging, "settings.json").readBytes()
        assertFalse("no key in plaintext on disk", String(staged, Charsets.ISO_8859_1).contains("sk-live-4242"))
        assertTrue(PrefsFileCipher.isWrapped(staged))
        val opened = JsonInstant.decodeFromString(Settings.serializer(), String(PrefsFileCipher.unwrap(staged, keys), Charsets.UTF_8))
        assertEquals("sk-live-4242", (opened.providers.single() as ProviderSetting.OpenAI).apiKey)
        assertFalse(File(staging, "secrets.json").exists())
    }

    @Test
    fun `the next start opens the sealed file and hands the settings over`() {
        val root = temp.newFolder("backup-restore")
        val restore = PendingRestore(
            root = root,
            databaseFile = File(temp.newFolder("databases"), "rikka_hub"),
            filesDir = temp.newFolder("files"),
            openSettings = { String(PrefsFileCipher.unwrap(it, keys), Charsets.UTF_8) },
        )
        val staging = restore.createStagingDirectory()
        File(staging, "settings.json").writeBytes(seal("""{"restored":true}""".toByteArray()))
        restore.publish(staging)

        var applied: String? = null
        val done = kotlinx.coroutines.runBlocking { restore.apply { applied = it } }

        assertTrue(done)
        assertEquals("""{"restored":true}""", applied)
    }

    @Test
    fun `a masked archive is not merged with an unreadable live store`() {
        for (unreadable in listOf(null, Settings(init = true, providers = listOf(liveProvider)))) {
            val staging = temp.newFolder()
            File(staging, "settings.json").writeText(maskedArchive())

            val problem = stagePendingSettings(staging, JsonInstant, archiveHasManifest = true, live = unreadable, seal = seal)

            assertNotNull("$unreadable: reported, not merged", problem)
            assertFalse("$unreadable: no settings with blanked keys staged", File(staging, "settings.json").exists())
        }
    }

    @Test
    fun `a masked archive takes the live keys when the store reads`() {
        val staging = temp.newFolder()
        File(staging, "settings.json").writeText(maskedArchive())

        assertNull(stagePendingSettings(staging, JsonInstant, archiveHasManifest = true, live = live, seal = seal))

        val opened = JsonInstant.decodeFromString(
            Settings.serializer(),
            String(PrefsFileCipher.unwrap(File(staging, "settings.json").readBytes(), keys), Charsets.UTF_8),
        )
        assertEquals("sk-live-4242", (opened.providers.single() as ProviderSetting.OpenAI).apiKey)
    }

    @Test
    fun `a provider added after the backup survives both kinds of archive`() {
        // Monday's DeepSeek key, then Wednesday's restore of Sunday's backup: the archive has never
        // heard of that provider, with or without its credentials.
        val added = ProviderSetting.OpenAI(name = "deepseek", apiKey = "sk-monday")
        val phone = Settings(providers = listOf(liveProvider, added))
        for (asSecrets in listOf(true, false)) {
            val staging = temp.newFolder()
            if (asSecrets) {
                File(staging, "secrets.json").writeText(JsonInstant.encodeToString(Settings.serializer(), live))
            } else {
                File(staging, "settings.json").writeText(maskedArchive())
            }

            assertNull(stagePendingSettings(staging, JsonInstant, archiveHasManifest = true, live = phone, seal = seal))

            val opened = JsonInstant.decodeFromString(
                Settings.serializer(),
                String(PrefsFileCipher.unwrap(File(staging, "settings.json").readBytes(), keys), Charsets.UTF_8),
            )
            assertEquals("secrets=$asSecrets", listOf(liveProvider.id, added.id), opened.providers.map { it.id })
            assertEquals("sk-monday", (opened.providers[1] as ProviderSetting.OpenAI).apiKey)
        }
    }

    /** The default export: the same provider with its key masked. */
    private fun maskedArchive(): String {
        val archived = Settings(providers = listOf(liveProvider.copy(apiKey = "sk-archive")))
        return redactSettingsJsonForBackup(JsonInstant, JsonInstant.encodeToString(Settings.serializer(), archived))
            .also { assertTrue(it.contains(SecretRedaction.MASK)) }
    }
}
