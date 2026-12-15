package me.rerere.rikkahub.ui.hooks

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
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
 * An undo restore installs the settings file by rename at the next launch. The theme (and the
 * assist panel's settings) composed above RestoreGate and opened the settings store at once; a
 * store opened before the swap keeps the old file and writes it back over the restored one on
 * its next save, so the undo's settings and keys came back reverted. The store now opens only
 * once the restore gate has settled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsAfterRestoreTest {
    @get:Rule val compose = createComposeRule()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope()
    private var opened = 0

    private class StoredOnly(stored: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(stored)
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
    }

    @Before
    fun setUp() {
        startKoin {
            modules(
                module {
                    single { PebbleEngine.Builder().build() }
                    single {
                        opened++
                        SettingsStore(
                            context = RuntimeEnvironment.getApplication(),
                            scope = scope,
                            dataStore = StoredOnly(emptyPreferences()),
                            rescueKey = SecretKeyProvider { key },
                        )
                    }
                },
            )
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    @Test
    fun `the settings store is not opened before a staged restore has settled`() {
        val restored = CompletableDeferred<Unit>()
        var seen: Settings? = null
        compose.setContent { seen = rememberUserSettingsState(restored).value }
        compose.waitForIdle()

        assertEquals("opened while a restore may still swap its file in", 0, opened)
        assertTrue("the placeholder until then", seen!!.init)

        restored.complete(Unit)
        compose.waitForIdle()

        assertEquals(1, opened)
    }

    @Test
    fun `once the restore has settled the stored settings come through`() {
        val restored = CompletableDeferred(Unit)
        var seen: Settings? = null
        compose.setContent { seen = rememberUserSettingsState(restored).value }

        // The store reads on its own threads; a busy test JVM can take a while.
        compose.waitUntil(timeoutMillis = 20_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            seen?.init == false
        }
        assertEquals(1, opened)
    }
}
