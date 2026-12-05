package me.rerere.rikkahub.data.intentions

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.workflow.trigger.AppForegroundDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 3.1 - the intentions store over real Room, wired to a real CommitmentStore. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IntentionsTest {

    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions
    private var now = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L
    private val available = mutableMapOf<String, Boolean>()

    private val ilqar = CueSpec(type = CueTypes.PERSON, person = "İlqar")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        // Wired both ways, as in DI: closing a commitment answers its cue.
        store = CommitmentStore(db.commitmentDao(), intentions = { intentions }, cueDao = db.intentionCueDao())
        val registrar = object : CueRegistrar {
            override suspend fun sync(rows: List<IntentionCueEntity>): Map<String, Boolean> =
                rows.filter { it.state == CueStates.ARMED && it.commitmentId in available }
                    .associate { it.commitmentId to available.getValue(it.commitmentId) }
        }
        intentions = Intentions(db.intentionCueDao(), store, clock = { now }, registrar = registrar)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun commitment(text: String = "Ask İlqar about the dataset") = store.add(text, nowMs = now)

    @Test
    fun `attach armed, attach a draft, then arm it`() = runBlocking {
        val asked = commitment()
        val proposed = commitment("Send Rauf the slides")
        intentions.attach(asked, ilqar, CueOrigins.EXPLICIT, armed = true)
        intentions.attach(proposed, CueSpec(type = CueTypes.PERSON, person = "Rauf"), CueOrigins.IMPLICIT, armed = false)

        assertEquals(CueStates.ARMED, intentions.cue(asked)?.state)
        assertEquals(now, intentions.cue(asked)?.armedAt)
        assertEquals(CueStates.DRAFT, intentions.cue(proposed)?.state)
        assertEquals(listOf(asked to ilqar), intentions.armedSnapshot().map { it.first.commitmentId to it.second })

        now += hour
        intentions.arm(proposed)
        assertEquals(setOf(asked, proposed), intentions.armedSnapshot().map { it.first.commitmentId }.toSet())
        assertEquals(now, intentions.cue(proposed)?.armedAt)
    }

    @Test
    fun `answering done closes the commitment without a deadlock`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        intentions.transition(id, CueEvent.Matched(now))
        withTimeout(5_000) { intentions.answer(id, CueEvent.Done) }
        assertEquals(CueStates.DONE, intentions.cue(id)?.state)
        assertEquals(CommitmentStatus.DONE, store.allFlow.first().single { it.id == id }.status)
        assertTrue(intentions.armedSnapshot().isEmpty())
    }

    @Test
    fun `closing the commitment elsewhere finishes the cue`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        withTimeout(5_000) { store.setStatus(id, CommitmentStatus.DROPPED, now) }
        assertEquals(CueStates.DONE, intentions.cue(id)?.state)
        assertTrue(intentions.armedSnapshot().isEmpty())
    }

    @Test
    fun `the snapshot and the app hook count follow every write`() = runBlocking {
        val id = commitment("Check the arXiv follow-up")
        intentions.attach(id, CueSpec(type = CueTypes.APP, pkg = "org.arxiv.app", appLabel = "arXiv"), CueOrigins.EXPLICIT, armed = true)
        assertEquals(1, IntentionCueRegistry.snapshot?.app?.size)
        assertEquals(1, AppForegroundDispatcher.intentionAppCueCount)

        intentions.answer(id, CueEvent.Never)
        assertEquals(CueStates.CANCELLED, intentions.cue(id)?.state)
        assertTrue(intentions.armedSnapshot().isEmpty())
        assertEquals(0, IntentionCueRegistry.snapshot?.app?.size)
        assertEquals(0, AppForegroundDispatcher.intentionAppCueCount)
    }

    @Test
    fun `a cue whose commitment closed without it is retired on resume`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        // Closed straight in the table (an older path, a restore): the next load notices.
        db.commitmentDao().setStatus(id, CommitmentStatus.DONE, now)
        intentions.resume()
        assertEquals(CueStates.DONE, intentions.cue(id)?.state)
        assertTrue(intentions.armedSnapshot().isEmpty())
    }

    @Test
    fun `not now re-arms after a pause and counts as seen`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        assertEquals(CueStates.FIRED, intentions.transition(id, CueEvent.Matched(now))?.state)
        // A second match on the same arming changes nothing.
        assertNull(intentions.transition(id, CueEvent.Matched(now + 1)))

        now += hour
        intentions.answer(id, CueEvent.NotNow(now))
        val cue = intentions.cue(id)!!
        assertEquals(CueStates.ARMED, cue.state)
        assertEquals(now + IntentionLifecycle.NOT_NOW_COOLDOWN_MS, cue.cooldownUntil)
        assertEquals(1, cue.exposures)
        assertEquals(now, cue.lastExposureAt)
    }

    @Test
    fun `encounters an hour apart count, closer ones once`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.IMPLICIT, armed = false)
        intentions.noteExposure(id)
        now += 10 * 60 * 1000L
        intentions.noteExposure(id)
        assertEquals(1, intentions.cue(id)?.exposures)
        now += 2 * hour
        intentions.noteExposure(id)
        assertEquals(2, intentions.cue(id)?.exposures)
        assertEquals(now, intentions.cue(id)?.lastExposureAt)
    }

    @Test
    fun `a mention in chat counts as seen`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        assertNull(intentions.onOwnerMessage("What's the weather like?"))
        assertEquals(0, intentions.cue(id)?.exposures)
        intentions.onOwnerMessage("I still need to ask Ilqar about that dataset")
        assertEquals(1, intentions.cue(id)?.exposures)
    }

    @Test
    fun `an unavailable cue is flagged, and the flag clears`() = runBlocking {
        val id = commitment()
        available[id] = false
        intentions.attach(id, ilqar, CueOrigins.EXPLICIT, armed = true)
        assertTrue(intentions.cue(id)!!.unavailable)
        available[id] = true
        intentions.resume()
        assertFalse(intentions.cue(id)!!.unavailable)
    }

    @Test
    fun `remove drops the cue and the flow sees it`() = runBlocking {
        val id = commitment()
        intentions.attach(id, ilqar, CueOrigins.TOOL, armed = true)
        assertEquals(listOf(id), intentions.cuesFlow.first().map { it.commitmentId })
        intentions.remove(id)
        assertNull(intentions.cue(id))
        assertTrue(intentions.cuesFlow.first().isEmpty())
        assertTrue(intentions.armedSnapshot().isEmpty())
    }
}
