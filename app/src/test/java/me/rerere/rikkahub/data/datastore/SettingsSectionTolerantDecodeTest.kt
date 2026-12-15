package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

/**
 * One field of a settings section that no longer decoded (a font this build does not have, a
 * value of the wrong type, a backup item from a newer build) reset the whole section: the
 * nickname, the WebDAV server and its login all came back empty, and the next write saved that.
 * Now only the unreadable field falls back, the stored value is kept aside, and the owner is
 * told once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSectionTolerantDecodeTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class StoredOnly(stored: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(stored)
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
    }

    private val scope = AppScope()
    private val rescueDir get() = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "settings-rescue")

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        rescueDir.deleteRecursively()
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun store(vararg stored: Pair<String, String>) = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = StoredOnly(preferencesOf(*stored.map { (k, v) -> stringPreferencesKey(k) to v }.toTypedArray())),
        rescueKey = SecretKeyProvider { key },
    )

    @Test
    fun `a font this build does not have reads as the default and keeps the rest`() = runBlocking {
        val display = store("display_setting" to """{"userNickname":"Sam","chatFontFamily":"COMIC_SANS"}""")
            .settingsFlowRaw.first().displaySetting

        assertEquals("Sam", display.userNickname)
        assertEquals(ChatFontFamily.DEFAULT, display.chatFontFamily)
    }

    @Test
    fun `a field of the wrong type is dropped on its own`() = runBlocking {
        val display = store("display_setting" to """{"userNickname":"Sam","showUserAvatar":"yes"}""")
            .settingsFlowRaw.first().displaySetting

        assertEquals("Sam", display.userNickname)
        assertEquals(DisplaySetting().showUserAvatar, display.showUserAvatar)
    }

    @Test
    fun `a backup item from a newer build keeps the WebDAV server and login`() = runBlocking {
        val webDav = store(
            "webdav_config" to """{"url":"https://dav.example","username":"me","password":"pw","items":["DATABASE","SOMETHING_NEW"]}""",
        ).settingsFlowRaw.first().webDavConfig

        assertEquals("https://dav.example", webDav.url)
        assertEquals("me", webDav.username)
        assertEquals("pw", webDav.password)
        assertEquals(WebDavConfig().items, webDav.items)
    }

    @Test
    fun `a lossy read keeps the stored value aside and is announced once`() = runBlocking {
        val store = store("display_setting" to """{"userNickname":"Sam","showUserAvatar":"yes"}""")
        store.settingsFlowRaw.first()

        assertTrue(rescueDir.listFiles().orEmpty().single().name.startsWith("display_setting-"))
        assertEquals(listOf("display_setting"), store.takeRescueNotice())
        store.settingsFlowRaw.first()
        assertEquals(emptyList<String>(), store.takeRescueNotice())
    }

    /**
     * These four read as empty on a decode error with no copy kept, and the next write saved the
     * empty value: deleted built-in providers came back and research watches were gone for good.
     */
    @Test
    fun `deleted providers, search domains and research watches keep a rescue copy when unreadable`() = runBlocking {
        val kept = "6f2c1a54-0d0b-4f0e-9a51-2a3c4d5e6f70"
        val store = store(
            "deleted_builtin_provider_ids" to """["$kept","not-a-uuid"]""",
            "search_blocked_domains" to "spam.example",
            "search_boosted_domains" to """["docs.example",{"domain":"x"}]""",
            "research_watches" to """{"topic":"solar panel prices"}""",
        )

        val settings = store.settingsFlowRaw.first()

        assertEquals("the readable entries stay", setOf(kotlin.uuid.Uuid.parse(kept)), settings.deletedBuiltInProviderIds)
        assertEquals(listOf("docs.example"), settings.searchBoostedDomains)
        assertEquals(emptyList<String>(), settings.searchBlockedDomains)
        val rescued = listOf("deleted_builtin_provider_ids", "research_watches", "search_blocked_domains", "search_boosted_domains")
        assertEquals(rescued, rescueDir.listFiles().orEmpty().map { it.name.substringBeforeLast('-') }.sorted())
        assertEquals(rescued, store.takeRescueNotice())
    }
}
