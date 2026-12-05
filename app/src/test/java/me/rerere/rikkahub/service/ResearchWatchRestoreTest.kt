package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.pebbletemplates.pebble.PebbleEngine
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.testsupport.TestWorkManager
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

/**
 * Watched research questions lived in a SharedPreferences file and in WorkManager's database,
 * neither of which a backup carries: restoring a backup (or reinstalling) silently ended every
 * living report. They now live in the settings, and launch schedules exactly what is watched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchWatchRestoreTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var store: SettingsStore

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        TestWorkManager.init(context)
        store = SettingsStore(
            context = context,
            scope = scope,
            dataStore = PreferenceDataStoreFactory.create { File(context.filesDir, "watch-test-${System.nanoTime()}.preferences_pb") },
            rescueKey = SecretKeyProvider { key },
        )
    }

    @After
    fun tearDown() {
        TestWorkManager.shutdown(context)
        scope.cancel()
        stopKoin()
    }

    /**
     * The settings store loads on the main thread (AppScope), so a test that blocks the main
     * thread waiting for it never finishes. Run [block] on IO and keep the main looper turning.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun <T> onIo(block: suspend () -> T): T {
        val job = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.IO) { block() }
        val until = System.currentTimeMillis() + 20_000
        while (!job.isCompleted && System.currentTimeMillis() < until) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        check(job.isCompleted) { "timed out waiting for the settings store" }
        return runBlocking { job.await() }
    }

    private fun scheduled(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosByTag(ResearchWatches.WORK_TAG).get()
            .filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `a watched question comes back after its schedule is wiped`() = onIo {
        ResearchWatches.watch(context, store, "battery pack prices")
        // What a restore or reinstall leaves: the settings (from the backup), no scheduled work.
        WorkManager.getInstance(context).cancelAllWork().result.get()
        WorkManager.getInstance(context).pruneWork().result.get()

        ResearchWatches.syncAtLaunch(context, store)

        assertEquals(listOf("battery pack prices"), store.settingsFlowRaw.first().researchWatches)
        assertEquals(1, scheduled().size)
    }

    @Test
    fun `launch drops the schedule of a question no longer watched`() = onIo {
        ResearchWatches.watch(context, store, "battery pack prices")
        ResearchWatches.watch(context, store, "solar panel prices")
        store.update { it.copy(researchWatches = listOf("solar panel prices")) }

        ResearchWatches.syncAtLaunch(context, store)

        assertEquals(1, scheduled().size)
    }

    @Test
    fun `an older install's watches move into the settings once`() = onIo {
        context.getSharedPreferences("research_watches", Context.MODE_PRIVATE).edit()
            .putString(ResearchWatches.idOf("heat pumps"), "heat pumps").commit()

        ResearchWatches.syncAtLaunch(context, store)

        assertEquals(listOf("heat pumps"), store.settingsFlowRaw.first().researchWatches)
        assertTrue(context.getSharedPreferences("research_watches", Context.MODE_PRIVATE).all.isEmpty())
        assertEquals(1, scheduled().size)
    }
}
