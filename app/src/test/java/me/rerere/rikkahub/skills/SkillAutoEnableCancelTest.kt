package me.rerere.rikkahub.skills

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A stopped turn that was installing a skill must end stopped. The auto-enable step used to
 * catch the stop with every other error and hand back "auto-enable failed" as a normal result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SkillAutoEnableCancelTest {

    private val scope = AppScope()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** A store whose first read never arrives, so the step is parked when the stop lands. */
    private class ParkedStore(private val reading: CompletableDeferred<Unit>) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            reading.complete(Unit)
            awaitCancellation()
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a stop during auto-enable ends the call instead of reporting a failure`() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val store = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = ParkedStore(reading),
            rescueKey = SecretKeyProvider { key },
        )
        var outcome: AutoEnableOutcome? = null
        val job = launch(Dispatchers.Default) {
            outcome = applyAutoEnable(store, skillName = "weather", existedBeforeInstall = false)
        }
        reading.await()
        job.cancelAndJoin()

        assertTrue("the call ends cancelled", job.isCancelled)
        assertNull("no outcome is reported for a stopped call", outcome)
    }
}
