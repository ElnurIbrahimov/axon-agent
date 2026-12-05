package me.rerere.rikkahub.data.commitments

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueStates
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.intentions.Intentions
import me.rerere.rikkahub.data.intentions.spec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan 3.3 - a cue the extractor found rides in with its commitment as a DRAFT (origin
 * implicit): nothing fires until he taps Arm. Each type becomes its stored spec; an app or place
 * name is matched to the installed app or known place when one fits. Real in-memory Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentStoreCueTest {

    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions

    private val apps = listOf(
        LaunchableApp("Gmail", "com.google.android.gm"),
        LaunchableApp("Telegram", "org.telegram.messenger"),
    )
    private val office = KnownPlaceEntity(
        placeKey = "40.409,49.867",
        label = "Office",
        namedByOwner = true,
        lat = 40.409,
        lng = 49.867,
        visits = 12,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = CommitmentStore(
            db.commitmentDao(),
            intentions = { intentions },
            cueDao = db.intentionCueDao(),
            cueTargets = CueTargets(launchable = { apps }, phoneLogDao = db.phoneLogDao()),
        )
        intentions = Intentions(dao = db.intentionCueDao(), commitments = store)
        runBlocking { db.phoneLogDao().upsertPlace(office) }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun idOf(text: String): String = db.commitmentDao().activeOnce().single { it.text == text }.id

    private suspend fun cueOf(text: String): IntentionCueEntity? = db.intentionCueDao().get(idOf(text))

    @Test
    fun `an implicit cue is attached as a draft, never armed`() = runBlocking {
        val inserted = store.addDrafts(
            listOf(CommitmentDraft("Ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Ilqar"))),
            sourceConversationId = "c1",
        )
        assertEquals(1, inserted)
        val row = cueOf("Ask Ilqar about the dataset")!!
        assertEquals(CueStates.DRAFT, row.state)
        assertEquals(CueOrigins.IMPLICIT, row.origin)
        assertNull(row.armedAt)
        assertTrue(intentions.armedSnapshot().isEmpty())
    }

    @Test
    fun `a draft without a cue attaches nothing`() = runBlocking {
        store.addDrafts(listOf(CommitmentDraft("Send Sarah the draft")), sourceConversationId = "c1")
        assertTrue(db.intentionCueDao().all().isEmpty())
    }

    @Test
    fun `each cue type maps to its spec`() = runBlocking {
        store.addDrafts(
            listOf(
                CommitmentDraft("Ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Ilqar")),
                CommitmentDraft("Archive the old newsletters", cue = CueDraft(CueTypes.APP, "gmail")),
                CommitmentDraft("Clean up the meeting notes", cue = CueDraft(CueTypes.APP, "Notion")),
                CommitmentDraft("Return the borrowed charger", cue = CueDraft(CueTypes.PLACE, "the office")),
                CommitmentDraft("Renew the gym membership", cue = CueDraft(CueTypes.PLACE, "gym")),
                CommitmentDraft("Bring up the hiring plan", cue = CueDraft(CueTypes.CALENDAR, "standup")),
                CommitmentDraft("Share the quarterly numbers", cue = CueDraft(CueTypes.TOPIC, "budget, Q4 plan")),
                CommitmentDraft("Back up the phone photos", cue = CueDraft(CueTypes.WIFI_CHARGING, "")),
            ),
            sourceConversationId = "c1",
        )
        val expected = mapOf(
            "Ask Ilqar about the dataset" to CueSpec(type = CueTypes.PERSON, person = "Ilqar"),
            "Archive the old newsletters" to CueSpec(type = CueTypes.APP, pkg = "com.google.android.gm", appLabel = "Gmail"),
            // Not installed: the name he used is kept.
            "Clean up the meeting notes" to CueSpec(type = CueTypes.APP, appLabel = "Notion"),
            "Return the borrowed charger" to CueSpec(type = CueTypes.PLACE, placeKey = "40.409,49.867", placeLabel = "Office"),
            "Renew the gym membership" to CueSpec(type = CueTypes.PLACE, placeLabel = "gym"),
            "Bring up the hiring plan" to CueSpec(type = CueTypes.CALENDAR, titleContains = "standup"),
            "Share the quarterly numbers" to CueSpec(type = CueTypes.TOPIC, keywords = listOf("budget", "q4", "plan")),
            "Back up the phone photos" to CueSpec(type = CueTypes.WIFI_CHARGING),
        )
        for ((text, want) in expected) {
            val row = cueOf(text)!!
            assertEquals(text, want, row.spec())
            assertEquals(text, want.type, row.cueType)
            assertEquals(text, CueStates.DRAFT, row.state)
        }
    }

    @Test
    fun `a restated promise gains its cue, and a cue he has is kept`() = runBlocking {
        store.addDrafts(listOf(CommitmentDraft("Ask Ilqar about the dataset")), sourceConversationId = "c1")
        assertNull(cueOf("Ask Ilqar about the dataset"))

        store.addDrafts(
            listOf(CommitmentDraft("ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Ilqar"))),
            sourceConversationId = "c2",
        )
        val id = idOf("Ask Ilqar about the dataset")
        assertEquals("Ilqar", db.intentionCueDao().get(id)?.spec()?.person)

        intentions.arm(id)
        store.addDrafts(
            listOf(CommitmentDraft("Ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Rashad"))),
            sourceConversationId = "c3",
        )
        val row = db.intentionCueDao().get(id)!!
        assertEquals("Ilqar", row.spec()?.person)
        assertEquals(CueStates.ARMED, row.state)
        assertEquals(1, db.commitmentDao().activeOnce().size)
    }

    @Test
    fun `closing a commitment closes its cue, deleting it removes the cue`() = runBlocking {
        store.addDrafts(
            listOf(
                CommitmentDraft("Ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Ilqar")),
                CommitmentDraft("Back up the phone photos", cue = CueDraft(CueTypes.WIFI_CHARGING, "")),
            ),
            sourceConversationId = "c1",
        )
        val asked = idOf("Ask Ilqar about the dataset")
        val backup = idOf("Back up the phone photos")
        intentions.arm(asked)

        store.setStatus(asked, CommitmentStatus.DONE)
        assertEquals(CueStates.DONE, db.intentionCueDao().get(asked)?.state)
        assertTrue(intentions.armedSnapshot().isEmpty())

        store.delete(backup)
        assertNull(db.intentionCueDao().get(backup))
    }

    @Test
    fun `without cues wired the promise is still saved`() = runBlocking {
        val bare = CommitmentStore(db.commitmentDao())
        val inserted = bare.addDrafts(
            listOf(CommitmentDraft("Ask Ilqar about the dataset", cue = CueDraft(CueTypes.PERSON, "Ilqar"))),
            sourceConversationId = "c1",
        )
        assertEquals(1, inserted)
        assertTrue(db.intentionCueDao().all().isEmpty())
        assertTrue(bare.cues().isEmpty())
    }
}
