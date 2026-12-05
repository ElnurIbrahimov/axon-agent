package me.rerere.rikkahub.data.intentions

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 3.2 - "next time we talk about Lighthouse": one volatile line, only for an armed topic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TopicCueTest {

    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private lateinit var intentions: Intentions
    private val now = 1_800_000_000_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = CommitmentStore(db.commitmentDao())
        intentions = Intentions(db.intentionCueDao(), store, clock = { now })
    }

    @After
    fun tearDown() = db.close()

    private suspend fun topic(text: String, vararg keywords: String, armed: Boolean = true): String {
        val id = store.add(text, nowMs = now)
        intentions.attach(id, CueSpec(type = CueTypes.TOPIC, keywords = keywords.toList()), CueOrigins.EXPLICIT, armed)
        return id
    }

    @Test
    fun `an armed topic his message touches adds one line`() = runBlocking {
        topic("Ask Rauf about the Lighthouse ablation", "Lighthouse")
        assertEquals(
            "Open intention on this topic: Ask Rauf about the Lighthouse ablation",
            intentions.onOwnerMessage("How is the lighthouse paper going?"),
        )
        assertNull(intentions.onOwnerMessage("What's for dinner?"))
        // Words, not letters: "light" is not "Lighthouse".
        assertNull(intentions.onOwnerMessage("Is the light on?"))
    }

    @Test
    fun `a draft topic adds nothing`() = runBlocking {
        topic("Ask Rauf about the Lighthouse ablation", "Lighthouse", armed = false)
        assertNull(intentions.onOwnerMessage("How is the lighthouse paper going?"))
    }

    @Test
    fun `a closed commitment adds nothing`() = runBlocking {
        val id = topic("Ask Rauf about the Lighthouse ablation", "Lighthouse")
        store.setStatus(id, CommitmentStatus.DONE, now)
        assertNull(intentions.onOwnerMessage("How is the lighthouse paper going?"))
    }

    @Test
    fun `inflected words and phrases match, folded`() = runBlocking {
        topic("Send the dataset to Şəbnəm", "dataset")
        topic("Rerun the deep research on GPUs", "deep research")
        assertEquals(
            "Open intention on this topic: Send the dataset to Şəbnəm",
            intentions.onOwnerMessage("Datasetin son versiyası hazırdır"),
        )
        assertEquals(
            "Open intention on this topic: Rerun the deep research on GPUs",
            intentions.onOwnerMessage("Start a Deep Research run"),
        )
        assertNull(intentions.onOwnerMessage("deep learning research"))
    }
}
