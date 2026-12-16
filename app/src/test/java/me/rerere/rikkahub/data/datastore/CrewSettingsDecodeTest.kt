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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.utils.JsonInstant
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
import javax.crypto.KeyGenerator
import kotlin.uuid.Uuid

/**
 * B7a, MIG-4 (and MIG-2's decode half): a store holding the old shape (unlinked rosters and the
 * shared library under `sub_agents`) reads as crews on every decode, with the same member ids
 * each time, before anything is written; once written, it reads back the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewSettingsDecodeTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    /** Off the main looper: the store's collector must run while the test waits on update{}. */
    private val scope = AppScope(kotlinx.coroutines.Dispatchers.Default)

    /** In memory, readable and writable, like the device's store. */
    private class MemoryStore(@Volatile var prefs: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(prefs) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(prefs).also { prefs = it }
    }

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun store(data: DataStore<Preferences>) = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = data,
        rescueKey = SecretKeyProvider { key },
    )

    private val scout = SubAgentProfile(id = Uuid.parse("60000000-0000-4000-8000-000000000001"), name = "Scout", systemPrompt = "You find things.")
    private val writer = SubAgentProfile(id = Uuid.parse("60000000-0000-4000-8000-000000000002"), name = "Writer", systemPrompt = "You write.")
    private val lead = Assistant(
        id = Uuid.parse("60000000-0000-4000-8000-0000000000aa"),
        name = "Axon",
        localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.SubAgents),
        subAgents = listOf(scout),
    )

    private fun oldShape(): Preferences = preferencesOf(
        stringPreferencesKey("assistants") to JsonInstant.encodeToString(ListSerializer(Assistant.serializer()), listOf(lead)),
        stringPreferencesKey("sub_agents") to JsonInstant.encodeToString(ListSerializer(SubAgentProfile.serializer()), listOf(writer)),
    )

    /** The crew part of the settings: who exists, their seats, the library and the tags. */
    private fun crewOf(s: Settings) = Triple(s.assistants, s.subAgents, s.assistantTags)

    @Test
    fun `the old shape reads as crews, with the same ids on every fresh decode`() = runBlocking {
        val first = store(MemoryStore(oldShape())).settingsFlowRaw.first()
        val second = store(MemoryStore(oldShape())).settingsFlowRaw.first()

        val seats = first.assistants.single { it.id == lead.id }.subAgents
        assertEquals(listOf(scout.id, writer.id), seats.map { it.id })
        assertEquals(
            listOf(CrewIds.member(lead.id.toString(), scout.id), CrewIds.member(lead.id.toString(), writer.id)),
            seats.map { it.linkedAssistantId },
        )
        assertEquals(seats.map { it.linkedAssistantId }, first.assistants.filter { it.isCrewMember() }.map { it.id })
        assertTrue("the library is empty after decode", first.subAgents.isEmpty())
        assertTrue(first.assistantTags.any { it.id == CREW_MEMBERS_TAG_ID })
        assertEquals("two fresh decodes of the same store agree", crewOf(first), crewOf(second))
    }

    @Test
    fun `once written, the store reads back the same crews`() = runBlocking {
        val memory = MemoryStore(oldShape())
        val settingsStore = store(memory)
        val decoded = settingsStore.settingsFlowRaw.first()

        settingsStore.update { it }

        val stored = memory.prefs[stringPreferencesKey("sub_agents")]
        assertEquals("the library is written empty", "[]", stored)
        assertEquals(crewOf(decoded), crewOf(store(MemoryStore(memory.prefs)).settingsFlowRaw.first()))
    }
}
