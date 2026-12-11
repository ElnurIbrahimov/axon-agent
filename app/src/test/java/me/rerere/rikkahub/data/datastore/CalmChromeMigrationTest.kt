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
 * Calm messages: an install that had the model name and the floating jumper on is moved to the
 * calm defaults once, and its faces come on once; a switch changed afterwards keeps its value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalmChromeMigrationTest {

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class StoredOnly(stored: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(stored)
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
    }

    private val scope = AppScope()

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private fun displayStored(json: String) = runBlocking {
        SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = StoredOnly(preferencesOf(stringPreferencesKey("display_setting") to json)),
            rescueKey = SecretKeyProvider { key },
        ).settingsFlowRaw.first().displaySetting
    }

    @Test
    fun `new installs start calm, with the faces showing`() {
        val fresh = DisplaySetting()
        assertTrue(fresh.showUserAvatar)
        assertTrue(fresh.showModelIcon)
        assertFalse(fresh.showModelName)
        assertFalse(fresh.showMessageJumper)
    }

    @Test
    fun `an older install is moved to the calm defaults once`() {
        val moved = DisplaySetting(
            showUserAvatar = true,
            showModelIcon = true,
            showModelName = true,
            showMessageJumper = true,
        ).withCalmChrome()

        assertTrue(moved.showUserAvatar)
        assertTrue(moved.showModelIcon)
        assertFalse(moved.showModelName)
        assertFalse(moved.showMessageJumper)
        assertTrue(moved.calmChromeApplied)
    }

    @Test
    fun `faces an earlier calm move turned off come back once`() {
        val earlier = DisplaySetting(showUserAvatar = false, showModelIcon = false, calmChromeApplied = true)

        val read = earlier.withCalmChrome()

        assertTrue(read.showUserAvatar)
        assertTrue(read.showModelIcon)
        assertTrue(read.facesRestored)
    }

    @Test
    fun `faces turned off after they came back stay off`() {
        val chosen = DisplaySetting(
            showUserAvatar = false,
            showModelIcon = false,
            calmChromeApplied = true,
            facesRestored = true,
        )

        val read = chosen.withCalmChrome()

        assertFalse(read.showUserAvatar)
        assertFalse(read.showModelIcon)
    }

    @Test
    fun `a switch turned back on after the move stays on`() {
        val chosen = DisplaySetting(showModelName = true, showMessageJumper = true, calmChromeApplied = true)

        val read = chosen.withCalmChrome()

        assertTrue(read.showModelName)
        assertTrue(read.showMessageJumper)
    }

    @Test
    fun `the stored settings are read through the move`() {
        val old = displayStored("""{"userNickname":"Sam","showUserAvatar":true,"showModelIcon":true,"showModelName":true,"showMessageJumper":true}""")
        assertTrue(old.showUserAvatar)
        assertTrue(old.showModelIcon)
        assertFalse(old.showModelName)
        assertFalse(old.showMessageJumper)
        assertTrue(old.calmChromeApplied)

        val after = displayStored("""{"showModelName":true,"calmChromeApplied":true}""")
        assertTrue(after.showModelName)

        val calmedFacesOff = displayStored("""{"showUserAvatar":false,"showModelIcon":false,"calmChromeApplied":true}""")
        assertTrue(calmedFacesOff.showUserAvatar)
        assertTrue(calmedFacesOff.showModelIcon)

        val chosenOff = displayStored("""{"showUserAvatar":false,"showModelIcon":false,"calmChromeApplied":true,"facesRestored":true}""")
        assertFalse(chosenOff.showUserAvatar)
        assertFalse(chosenOff.showModelIcon)
    }
}
