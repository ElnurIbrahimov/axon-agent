package me.rerere.rikkahub.service

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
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
import me.rerere.rikkahub.data.model.Assistant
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
 * Every scheduled-job run, Telegram message and sub-agent opened its chat the way the chat screen
 * does, which made that chat's assistant the app's current one: the assistant the owner picked
 * kept switching behind their back. Only the chat screen selects now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundChatAssistantTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private lateinit var store: SettingsStore

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        store = SettingsStore(
            context = context,
            scope = scope,
            dataStore = PreferenceDataStoreFactory.create { File(context.filesDir, "assistant-${System.nanoTime()}.preferences_pb") },
            rescueKey = SecretKeyProvider { key },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    /** The store loads on the main thread (AppScope): run [block] on IO and keep the main looper turning. */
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

    @Test
    fun `a chat opened in the background leaves the current assistant alone`() = onIo {
        val picked = Assistant(name = "Picked")
        val background = Assistant(name = "Cron")
        store.update { it.copy(assistants = listOf(picked, background), assistantId = picked.id) }

        selectAssistantOnOpen(selectAssistant = false, assistantId = background.id, settingsStore = store)
        assertEquals(picked.id, store.settingsFlowRaw.first().assistantId)

        selectAssistantOnOpen(selectAssistant = true, assistantId = background.id, settingsStore = store)
        assertEquals("the chat screen still selects", background.id, store.settingsFlowRaw.first().assistantId)
    }
}
