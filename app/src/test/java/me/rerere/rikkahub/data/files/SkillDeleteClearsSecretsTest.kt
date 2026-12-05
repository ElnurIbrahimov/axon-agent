package me.rerere.rikkahub.data.files

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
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

/**
 * A skill's stored secrets (API keys for run_js) were keyed by skill name and never removed:
 * deleting the skill left them, and a different skill later installed under the same name was
 * handed the old key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class SkillDeleteClearsSecretsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    @Volatile private var prefs: Preferences = emptyPreferences()
    private val dataStore = object : DataStore<Preferences> {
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

    private val secrets get() = context.getSharedPreferences("skill_secrets", Context.MODE_PRIVATE)

    @Test
    fun `deleting a skill forgets its secrets and keeps other skills' secrets`() = runBlocking {
        File(context.filesDir, "skills/weather").apply { mkdirs() }.resolve("SKILL.md")
            .writeText("---\nname: weather\ndescription: w\n---\nbody\n")
        secrets.edit().putString("skill_secret_weather__API_KEY", "sealed").putString("skill_iv_weather__API_KEY", "iv")
            .putString("skill_secret_maps__API_KEY", "keep").commit()

        val manager = SkillManager(context, SettingsStore(context, scope, dataStore))
        // The settings store loads on the main thread (AppScope): run the delete elsewhere and
        // keep the main looper turning, or the two wait on each other.
        val deleting = kotlinx.coroutines.GlobalScope.async(kotlinx.coroutines.Dispatchers.IO) { manager.deleteSkill("weather") }
        val until = System.currentTimeMillis() + 10_000
        while (!deleting.isCompleted && System.currentTimeMillis() < until) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("delete finished", deleting.isCompleted)
        assertTrue(deleting.await())

        assertFalse(secrets.contains("skill_secret_weather__API_KEY"))
        assertFalse(secrets.contains("skill_iv_weather__API_KEY"))
        assertTrue(secrets.contains("skill_secret_maps__API_KEY"))
    }
}
