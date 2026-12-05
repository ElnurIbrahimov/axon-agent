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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.uuid.Uuid

/**
 * One stored list entry that no longer decodes (an enum value this build has no constant for, a
 * broken field) used to fail the whole list: the assistants read as empty, came back as the
 * defaults, and the next write saved that. Entries now decode one by one, and the stored value
 * is kept aside before anything is dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsListTolerantDecodeTest {

    private val mine = Assistant(id = Uuid.parse("6f2c1a54-0d0b-4f0e-9a51-2a3c4d5e6f70"), name = "Mine")

    /** An assistant exported by a newer build: its reasoning level has no constant here. */
    private val fromNewerBuild = JsonObject(
        JsonInstant.parseToJsonElement(JsonInstant.encodeToString(Assistant(name = "Newer"))).jsonObject
            .toMutableMap()
            .apply { put("reasoningLevel", JsonPrimitive("ultra")) },
    )

    private val brokenId = """{"id":"not-a-uuid","name":"Broken"}"""

    private val storedAssistants =
        "[${JsonInstant.encodeToString(mine)},$fromNewerBuild,$brokenId]"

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

    private fun store() = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = StoredOnly(preferencesOf(stringPreferencesKey("assistants") to storedAssistants)),
        rescueKey = SecretKeyProvider { key },
    )

    @Test
    fun `undecodable entries are skipped and the valid one is kept`() {
        var droppedKey: String? = null

        val decoded = decodeListTolerant(storedAssistants, Assistant.serializer(), "assistants") { k, _ ->
            droppedKey = k
        }

        assertEquals(listOf(mine.id), decoded.map { it.id })
        assertEquals("Mine", decoded.single().name)
        assertEquals("assistants", droppedKey)
    }

    @Test
    fun `a list that decodes fully drops nothing`() {
        var dropped = false

        val decoded = decodeListTolerant("[${JsonInstant.encodeToString(mine)}]", Assistant.serializer(), "assistants") { _, _ ->
            dropped = true
        }

        assertEquals(listOf(mine.id), decoded.map { it.id })
        assertFalse(dropped)
    }

    @Test
    fun `the store keeps the owner's assistant instead of falling back to defaults`() = runBlocking {
        val assistants = store().settingsFlowRaw.first().assistants

        val kept = assistants.firstOrNull { it.id == mine.id }
        assertEquals("the valid stored assistant must survive", "Mine", kept?.name)
        assertFalse(assistants.any { it.name == "Newer" || it.name == "Broken" })
    }

    @Test
    fun `the stored value is kept aside once, sealed, before entries are dropped`() = runBlocking {
        val store = store()
        store.settingsFlowRaw.first()
        store.settingsFlowRaw.first()

        val kept = rescueDir.listFiles().orEmpty().toList()
        assertEquals("one copy per key per process", 1, kept.size)
        assertTrue(kept.single().name.startsWith("assistants-"))
        val raw = PrefsFileCipher.unwrap(kept.single().readBytes(), SecretKeyProvider { key }).toString(Charsets.UTF_8)
        assertEquals(storedAssistants, raw)
    }
}
