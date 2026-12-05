package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.commitments.CueTargets
import me.rerere.rikkahub.data.commitments.LaunchableApp
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueStates
import me.rerere.rikkahub.data.intentions.Intentions
import me.rerere.rikkahub.data.intentions.spec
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

/**
 * Memory plan 3.3 - the `commitments` tool's `add` takes `cue_type` + `cue`: the agent adds it at
 * his request, so the cue is armed at once with origin tool, and the reply is still verified by
 * reading the rows back. `list` shows each loop's cue and state; a bad cue writes nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentsToolCueTest {

    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = CommitmentStore(
            db.commitmentDao(),
            intentions = { intentions },
            cueDao = db.intentionCueDao(),
            cueTargets = CueTargets(
                launchable = { listOf(LaunchableApp("Gmail", "com.google.android.gm")) },
                phoneLogDao = db.phoneLogDao(),
            ),
        )
        intentions = Intentions(dao = db.intentionCueDao(), commitments = store)
    }

    @After
    fun tearDown() = db.close()

    private fun call(args: String, target: CommitmentStore = store): JsonObject = runBlocking {
        val part = commitmentsTool(target, "conv-1").execute(Json.parseToJsonElement(args)).single() as UIMessagePart.Text
        Json.parseToJsonElement(part.text).jsonObject
    }

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    @Test
    fun `add with a cue arms it for him as a tool cue and stays verified`() {
        val added = call("""{"action":"add","text":"Ask Ilqar about the dataset","cue_type":"person","cue":"Ilqar"}""")
        assertEquals("verified", added.text("effect"))
        assertEquals("person", added.text("cue_type"))
        assertEquals("Ilqar", added.text("cue"))
        assertEquals(CueStates.ARMED, added.text("cue_state"))
        val row = runBlocking { db.intentionCueDao().get(added.text("id")!!) }!!
        assertEquals(CueStates.ARMED, row.state)
        assertEquals(CueOrigins.TOOL, row.origin)
        assertEquals("Ilqar", row.spec()?.person)
    }

    @Test
    fun `an app named by the agent is matched to the installed app`() {
        val added = call("""{"action":"add","text":"Archive the old newsletters","cue_type":"app","cue":"gmail"}""")
        assertEquals("verified", added.text("effect"))
        assertEquals("Gmail", added.text("cue"))
        val spec = runBlocking { db.intentionCueDao().get(added.text("id")!!) }?.spec()
        assertEquals("com.google.android.gm", spec?.pkg)
    }

    @Test
    fun `list shows each loop's cue and its state`() {
        call("""{"action":"add","text":"Back up the phone photos","cue_type":"wifi_charging"}""")
        call("""{"action":"add","text":"Read the Q4 report"}""")
        val loops = call("""{"action":"list"}""")["loops"]!!.jsonArray.map { it.jsonObject }
        val cued = loops.single { it.text("text") == "Back up the phone photos" }
        assertEquals("wifi_charging", cued.text("cue_type"))
        assertNull(cued["cue"])
        assertEquals(CueStates.ARMED, cued.text("cue_state"))
        val plain = loops.single { it.text("text") == "Read the Q4 report" }
        assertNull(plain["cue_type"])
        assertNull(plain["cue_state"])
    }

    @Test
    fun `a bad cue is refused before anything is written`() {
        val bad = listOf(
            """{"action":"add","text":"Water the balcony plants","cue_type":"weather","cue":"rain"}""",
            """{"action":"add","text":"Water the balcony plants","cue_type":"person"}""",
            """{"action":"add","text":"Water the balcony plants","cue":"Ilqar"}""",
            """{"action":"add","text":"Water the balcony plants","cue_type":"person","cue":"${"x".repeat(61)}"}""",
        )
        for (args in bad) {
            val out = call(args)
            assertEquals(args, "bad_cue", out.text("error"))
            assertEquals(args, "failed", out.text("effect"))
        }
        assertEquals("0", call("""{"action":"list"}""").text("count"))
        assertTrue(runBlocking { db.intentionCueDao().all() }.isEmpty())
    }

    @Test
    fun `without cues wired the loop is saved and the reply says the cue was not`() {
        val bare = CommitmentStore(db.commitmentDao())
        val out = call("""{"action":"add","text":"Ask Ilqar about the dataset","cue_type":"person","cue":"Ilqar"}""", bare)
        assertEquals("unknown", out.text("effect"))
        assertFalse(out["cue_attached"]!!.jsonPrimitive.boolean)
        assertEquals("1", call("""{"action":"list"}""", bare).text("count"))
    }
}
