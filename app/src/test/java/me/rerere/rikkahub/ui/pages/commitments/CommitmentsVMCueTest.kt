package me.rerere.rikkahub.ui.pages.commitments

import android.app.Application
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.pebbletemplates.pebble.PebbleEngine
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.commitments.CommitmentDraft
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.commitments.CueDraft
import me.rerere.rikkahub.data.commitments.CueTargets
import me.rerere.rikkahub.data.commitments.LaunchableApp
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueStates
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.intentions.Intentions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Memory plan 3.3 - the Commitments page: a draft cue the extractor found is armed by his tap; the
 * "When…" picker turns each choice into the right cue and a picked cue is armed as his own; each
 * row's cue reaches the page with its state; opening the page counts one look per live cue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentsVMCueTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = CommitmentStore(db.commitmentDao(), intentions = { intentions }, cueDao = db.intentionCueDao())
        intentions = Intentions(dao = db.intentionCueDao(), commitments = store)
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
        db.close()
    }

    private fun vm() = CommitmentsVM(
        store = store,
        settingsStore = SettingsStore(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            dataStore = Memory(),
            rescueKey = SecretKeyProvider { key },
        ),
        intentions = intentions,
        cueTargets = CueTargets(
            launchable = { listOf(LaunchableApp("Gmail", "com.google.android.gm")) },
            phoneLogDao = db.phoneLogDao(),
        ),
    )

    private fun addDraft(text: String, cue: CueDraft): String = runBlocking {
        store.addDrafts(listOf(CommitmentDraft(text, cue = cue)), sourceConversationId = "c1")
        db.commitmentDao().activeOnce().single { it.text == text }.id
    }

    private fun waitUntil(condition: suspend () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** Lets the VM's launched work (init, a tap) run to its end: the main looper and Room's threads. */
    private fun settle() {
        val until = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `arm turns a draft cue into a waiting one`() {
        val id = addDraft("Ask Ilqar about the dataset", CueDraft(CueTypes.PERSON, "Ilqar"))
        assertEquals(CueStates.DRAFT, runBlocking { db.intentionCueDao().get(id)?.state })

        vm().arm(id)

        waitUntil { db.intentionCueDao().get(id)?.state == CueStates.ARMED }
    }

    @Test
    fun `the picker builds the right cue, and nothing while the choice is incomplete`() {
        val gmail = LaunchableApp("Gmail", "com.google.android.gm")
        val office = KnownPlaceEntity(placeKey = "40.409,49.867", label = "Office", namedByOwner = true, lat = 40.409, lng = 49.867)
        fun pick(type: String, text: String = "", app: LaunchableApp? = null, place: KnownPlaceEntity? = null, minutes: Int = 15) =
            CommitmentsVM.pickedCue(type, text, app, place, minutes)

        assertEquals(CueSpec(type = CueTypes.PERSON, person = "Ilqar"), pick(CueTypes.PERSON, "  Ilqar "))
        assertEquals(CueSpec(type = CueTypes.APP, pkg = "com.google.android.gm", appLabel = "Gmail"), pick(CueTypes.APP, "gm", app = gmail))
        assertEquals(
            CueSpec(type = CueTypes.PLACE, placeKey = "40.409,49.867", placeLabel = "Office"),
            pick(CueTypes.PLACE, place = office),
        )
        assertEquals(CueSpec(type = CueTypes.WIFI_CHARGING), pick(CueTypes.WIFI_CHARGING))
        assertEquals(
            CueSpec(type = CueTypes.CALENDAR, titleContains = "standup", minutesBefore = 30),
            pick(CueTypes.CALENDAR, "standup", minutes = 30),
        )
        assertEquals(CueSpec(type = CueTypes.TOPIC, keywords = listOf("budget", "q4")), pick(CueTypes.TOPIC, "Budget, Q4"))

        assertNull(pick(CueTypes.PERSON, "   "))
        assertNull(pick(CueTypes.APP, "gmail"))
        assertNull(pick(CueTypes.PLACE, "office"))
        assertNull(pick(CueTypes.CALENDAR))
        assertNull(pick(CueTypes.TOPIC, "the"))
    }

    @Test
    fun `a cue picked on add is armed as his own`() {
        vm().add("Back up the phone photos", null, CueSpec(type = CueTypes.WIFI_CHARGING))

        waitUntil { db.intentionCueDao().all().singleOrNull()?.state == CueStates.ARMED }
        val row = runBlocking { db.intentionCueDao().all().single() }
        assertEquals(CueOrigins.EXPLICIT, row.origin)
        assertEquals(CueTypes.WIFI_CHARGING, row.cueType)
    }

    @Test
    fun `each row's cue reaches the page with its state`() {
        val id = addDraft("Ask Ilqar about the dataset", CueDraft(CueTypes.PERSON, "Ilqar"))
        val vm = vm()
        val latest = AtomicReference<Map<String, CommitmentCue>>(emptyMap())
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { vm.cues.collect { latest.set(it) } }
        try {
            waitUntil { latest.get()[id]?.state == CueStates.DRAFT }
            assertEquals("Ilqar", latest.get()[id]?.spec?.person)
            vm.arm(id)
            waitUntil { latest.get()[id]?.state == CueStates.ARMED }
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun `opening the page counts no look, opening a row's menu counts one for that row`() {
        val looked = addDraft("Ask Ilqar about the dataset", CueDraft(CueTypes.PERSON, "Ilqar"))
        val other = addDraft("Back up the phone photos", CueDraft(CueTypes.WIFI_CHARGING, ""))
        runBlocking {
            intentions.arm(looked)
            intentions.arm(other)
        }

        val vm = vm()
        settle()
        assertEquals("page open alone is no look", 0, runBlocking { db.intentionCueDao().get(looked)?.exposures })
        assertEquals("page open alone is no look", 0, runBlocking { db.intentionCueDao().get(other)?.exposures })

        vm.lookedAt(looked)

        waitUntil { db.intentionCueDao().get(looked)?.exposures == 1 }
        settle()
        assertEquals(1, runBlocking { db.intentionCueDao().get(looked)?.exposures })
        assertEquals(0, runBlocking { db.intentionCueDao().get(other)?.exposures })
    }
}
