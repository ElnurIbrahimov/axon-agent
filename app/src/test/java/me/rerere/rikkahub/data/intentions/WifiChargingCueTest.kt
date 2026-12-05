package me.rerere.rikkahub.data.intentions

import android.app.Application
import androidx.room.Room
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 3.2 - "next time I'm on Wi-Fi and charging": one-shot work the OS starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WifiChargingCueTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions
    private var now = System.currentTimeMillis()

    private val wifi = CueSpec(type = CueTypes.WIFI_CHARGING)

    @Before
    fun setUp() {
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        store = CommitmentStore(db.commitmentDao())
        intentions = Intentions(
            db.intentionCueDao(),
            store,
            clock = { now },
            registrar = AndroidCueRegistrar(context, db.phoneLogDao()),
        )
    }

    @After
    fun tearDown() {
        db.close()
        TestWorkManager.shutdown(context)
    }

    private fun works(id: String) = TestWorkManager.infos(context, IntentionCueWorker.wifiWorkName(id))

    @Test
    fun `arming enqueues one work that waits for charging on an unmetered network`() = runBlocking {
        val id = store.add("Run the Termux backup", nowMs = now)
        intentions.attach(id, wifi, CueOrigins.EXPLICIT, armed = true)

        val work = works(id).single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        assertTrue(work.constraints.requiresCharging())
        assertEquals(NetworkType.UNMETERED, work.constraints.requiredNetworkType)
        assertEquals(0L, work.initialDelayMillis)

        // A restart re-registers without stacking a second request.
        intentions.resume()
        assertEquals(1, works(id).size)
    }

    @Test
    fun `a draft waits for Arm, and Never cancels the work`() = runBlocking {
        val id = store.add("Run the Termux backup", nowMs = now)
        intentions.attach(id, wifi, CueOrigins.IMPLICIT, armed = false)
        assertTrue(works(id).isEmpty())

        intentions.arm(id)
        assertEquals(WorkInfo.State.ENQUEUED, works(id).single().state)

        intentions.answer(id, CueEvent.Never)
        assertEquals(WorkInfo.State.CANCELLED, works(id).single().state)
    }

    @Test
    fun `after not now the next work starts when the pause ends`() = runBlocking {
        val id = store.add("Run the Termux backup", nowMs = now)
        intentions.attach(id, wifi, CueOrigins.EXPLICIT, armed = true)
        // The work that fired it has ended by the time he answers.
        intentions.transition(id, CueEvent.Matched(now))
        WorkManager.getInstance(context).cancelUniqueWork(IntentionCueWorker.wifiWorkName(id)).result.get()

        intentions.answer(id, CueEvent.NotNow(now))
        val next = works(id).single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue(next.constraints.requiresCharging())
        val pause = IntentionLifecycle.NOT_NOW_COOLDOWN_MS
        assertTrue("delay ${next.initialDelayMillis}", next.initialDelayMillis in (pause - 60_000L)..pause)
    }
}
