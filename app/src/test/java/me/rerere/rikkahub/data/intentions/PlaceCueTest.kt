package me.rerere.rikkahub.data.intentions

import android.Manifest
import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Memory plan 3.2 - place cues: a 150 m geofence on the known place; unavailable without location. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaceCueTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions
    private val now = 1_800_000_000_000L

    private val home = KnownPlaceEntity(placeKey = "40.3777,49.8920", label = "Home", lat = 40.3777, lng = 49.8920)
    private val atHome = CueSpec(type = CueTypes.PLACE, placeKey = home.placeKey, placeLabel = "Home")

    @Before
    fun setUp() {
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
    fun tearDown() = db.close()

    @Test
    fun `the fence sits on the known place, 150 m, with the cue's own id`() {
        val fence = PlaceCues.fenceFor("c1", atHome, listOf(home))
        assertEquals(PlaceFence("intention:c1", 40.3777, 49.8920, 150f), fence)
        // A forgotten place gives no fence.
        assertNull(PlaceCues.fenceFor("c1", atHome.copy(placeKey = "gone"), listOf(home)))
        // Arrivals map back to commitments; a workflow's geofence is not ours.
        assertEquals("c1", PlaceCues.commitmentIdOf("intention:c1"))
        assertNull(PlaceCues.commitmentIdOf("3f2a-workflow-id"))
        assertNull(PlaceCues.commitmentIdOf("intention:"))
    }

    @Test
    fun `without background location the cue shows unavailable`() = runBlocking {
        db.phoneLogDao().upsertPlace(home)
        val id = store.add("Water the plants", nowMs = now)
        intentions.attach(id, atHome, CueOrigins.EXPLICIT, armed = true)
        assertTrue(intentions.cue(id)!!.unavailable)
        assertEquals(CueStates.ARMED, intentions.cue(id)!!.state)

        // Fine location alone is not enough for a geofence that works in the background.
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        intentions.resume()
        assertTrue(intentions.cue(id)!!.unavailable)
    }
}
