package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import io.pebbletemplates.pebble.PebbleEngine
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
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
 * The nightly skill pass makes many model calls and ran as an ordinary background job, which the
 * system stops after about ten minutes: long passes were cut off part-way. It now runs in the
 * foreground like scheduled jobs and workflows. The engine is left out of the graph on purpose:
 * reaching it fails, so a foreground request recorded here was made before the engine ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForgeWorkerForegroundTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private val requested = mutableListOf<String>()

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(emptyPreferences()) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(emptyPreferences())
    }

    @Before
    fun setUp() {
        me.rerere.rikkahub.bootRestoreGate.complete(Unit)
        startKoin {
            modules(module {
                single<Context> { context }
                single { PebbleEngine.Builder().build() }
                single { SettingsStore(context, scope, dataStore) }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
    }

    @Test
    fun `the nightly pass runs in the foreground before the engine starts`() = runBlocking {
        val updater = object : ForegroundUpdater {
            override fun setForegroundAsync(context: Context, id: UUID, foregroundInfo: ForegroundInfo): ListenableFuture<Void> {
                requested += foregroundInfo.notification.extras.getCharSequence("android.text").toString()
                return androidx.concurrent.futures.ResolvableFuture.create<Void>().apply { set(null) }
            }
        }
        TestListenableWorkerBuilder<ForgeWorker>(context)
            .setInputData(workDataOf(ForgeWorker.KEY_MANUAL to true))
            .setForegroundUpdater(updater)
            .build()
            .doWork()

        assertEquals(listOf(context.getString(R.string.forge_background_run_label)), requested)
    }
}
