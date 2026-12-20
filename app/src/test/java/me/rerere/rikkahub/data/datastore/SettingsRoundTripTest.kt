package me.rerere.rikkahub.data.datastore

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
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
import javax.crypto.KeyGenerator

/**
 * Settings written through the store come back after a restart (a new store over the same file),
 * and the ones that must default on do. Replaces source pins (B9, P1t leftovers) that only checked
 * the store's text named each key: SmartRoutingWiringTest, AutomationControlTest, SearchStackWiringTest,
 * PlaceholderCacheTest, PrivacyPackTest, SearchCurationWiringTest, SearchSettingsResidualsTest and
 * MemoryRevisionWiringTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsRoundTripTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    /** Off the main looper: the store's collector must run while the test waits on update{}. */
    private val scope = AppScope(kotlinx.coroutines.Dispatchers.Default)

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun store(memory: Memory) = SettingsStore(
        context = RuntimeEnvironment.getApplication(),
        scope = scope,
        dataStore = memory,
        rescueKey = SecretKeyProvider { key },
    )

    @Test
    fun `automation, routing and search flags survive a restart`() = runBlocking {
        val memory = Memory()
        val first = store(memory)
        first.update {
            it.copy(
                smartRoutingEnabled = true,
                automationsPausedUntilMs = 1_900_000_000_000L,
                workflowFailureNotify = false,
                automationQuietStartHour = 22,
                automationQuietEndHour = 7,
                searchStackIntroduced = true,
                searchBlockedDomains = listOf("spam.example"),
                searchBoostedDomains = listOf("docs.example"),
                memoryExtractionFromToolsEnabled = true,
            )
        }

        val restarted = store(memory).settingsFlowRaw.first()

        assertTrue(restarted.smartRoutingEnabled)
        assertEquals(1_900_000_000_000L, restarted.automationsPausedUntilMs)
        assertFalse(restarted.workflowFailureNotify)
        assertEquals(22, restarted.automationQuietStartHour)
        assertEquals(7, restarted.automationQuietEndHour)
        assertTrue(restarted.searchStackIntroduced)
        assertEquals(listOf("spam.example"), restarted.searchBlockedDomains)
        assertEquals(listOf("docs.example"), restarted.searchBoostedDomains)
        assertTrue(restarted.memoryExtractionFromToolsEnabled)
    }

    @Test
    fun `switches stored under their on-disk names are read`() = runBlocking {
        // The names a phone's file already holds: a renamed key would reset his choice on upgrade
        // while the round trip above stayed green.
        val memory = Memory()
        memory.state.value = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.booleanPreferencesKey("smart_routing_enabled") to true,
            androidx.datastore.preferences.core.booleanPreferencesKey("memory_extraction_from_tools") to true,
        )

        val read = store(memory).settingsFlowRaw.first()

        assertTrue(read.smartRoutingEnabled)
        assertTrue(read.memoryExtractionFromToolsEnabled)
    }

    @Test
    fun `a result size below the floor is healed on read`() = runBlocking {
        val memory = Memory()
        store(memory).update { it.copy(searchCommonOptions = me.rerere.search.SearchCommonOptions(resultSize = 0)) }

        val restarted = store(memory).settingsFlowRaw.first()

        assertEquals(me.rerere.search.SearchCommonOptions.RESULT_SIZE_MIN, restarted.searchCommonOptions.resultSize)
    }

    @Test
    fun `an out-of-range result size is healed on read, and no engines at all read as the default one`() = runBlocking {
        val memory = Memory()
        store(memory).update {
            it.copy(
                searchCommonOptions = me.rerere.search.SearchCommonOptions(resultSize = 500),
                searchServices = emptyList(),
            )
        }

        val restarted = store(memory).settingsFlowRaw.first()

        assertEquals(me.rerere.search.SearchCommonOptions.RESULT_SIZE_MAX, restarted.searchCommonOptions.resultSize)
        assertEquals(listOf(me.rerere.search.SearchServiceOptions.DEFAULT), restarted.searchServices)
    }

    @Test
    fun `a fresh install notifies workflow failures, keeps placeholders cache-friendly and hides locked notifications`() = runBlocking {
        val fresh = store(Memory()).settingsFlowRaw.first()

        assertTrue(fresh.workflowFailureNotify)
        assertTrue(fresh.displaySetting.cacheFriendlyPlaceholders)
        assertFalse(fresh.smartRoutingEnabled)
        assertEquals(0L, fresh.automationsPausedUntilMs)
        assertFalse("screenshots are allowed until he turns it on", fresh.displaySetting.secureWindow)
        assertTrue("locked, a notification shows no words", fresh.displaySetting.hideNotificationContentOnLockScreen)
        assertTrue(fresh.searchBlockedDomains.isEmpty())
        assertTrue(fresh.searchBoostedDomains.isEmpty())
    }
}
