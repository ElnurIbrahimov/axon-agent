package me.rerere.rikkahub.data.ai.memory.selfmodel

import android.app.Application
import androidx.room.Room
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.memory.belief.BeliefMeta
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import me.rerere.rikkahub.data.forge.ForgeApplier
import me.rerere.rikkahub.data.forge.ForgeProposal
import me.rerere.rikkahub.data.forge.ForgeStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan 4.3 - a habit Axon is sure of (a procedure, >= 0.85, three separate
 * supports, words unchanged for 21 days) becomes ONE Forge proposal of kind "habit" a night,
 * drafted by one call and checked by the Forge's own validation. It is staged, never installed,
 * never proposed twice, and a draft that fails validation is dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HabitPromotionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dayMs = 24L * 60 * 60 * 1000
    private val now = 1_763_800_000_000L // 2025-11-22, UTC

    private lateinit var db: AppDatabase
    private lateinit var root: File

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        root = tmp.newFolder("files")
    }

    @After
    fun tearDown() = db.close()

    /** A fake fast model: records every prompt, answers [answer]. */
    private class FakeModel(var answer: String?) {
        val prompts = mutableListOf<String>()
        val ask: suspend (String) -> String? = { prompt ->
            prompts += prompt
            answer
        }
    }

    private fun draft(
        name: String = "weekly-review",
        body: String = "## When\nSunday evenings, when he plans the week.\n\n## How\n1. List the open loops.\n2. Ask which to drop.",
    ) = buildJsonObject {
        put("name", name)
        put("title", "Weekly review")
        put("description", "Use on Sunday evenings when he plans the week.")
        put("body", body)
    }.toString()

    private fun promotion(model: FakeModel, skills: Set<String> = emptySet()) = HabitPromotion(
        beliefDao = db.beliefDao(),
        memoryDao = db.memoryDao(),
        filesRoot = root,
        skillNames = { skills },
        ask = model.ask,
    )

    private suspend fun habit(
        content: String = "On Sunday evenings he reviews the week and drops one open loop",
        kind: String = "procedure",
        confidence: Double = 0.9,
        supports: Int = 3,
        unchangedDays: Long = 30,
        quiet: Boolean = false,
        extraTags: String = "",
        extra: List<MemoryEvidenceEntity> = emptyList(),
    ): Int {
        val changedAt = now - unchangedDays * dayMs
        val id = db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = "__global__",
                content = content,
                createdAt = changedAt,
                updatedAt = changedAt,
                tags = listOf("kind:$kind", extraTags).filter { it.isNotEmpty() }.joinToString(","),
            ),
        ).toInt()
        db.beliefDao().upsertBelief(
            MemoryBeliefEntity(
                memoryId = id,
                sourceType = "said",
                conf0 = 0.85,
                confidence = confidence,
                quiet = quiet,
                createdAt = changedAt,
                updatedAt = changedAt,
            ),
        )
        repeat(supports) { index ->
            db.beliefDao().insertEvidence(
                MemoryEvidenceEntity(
                    memoryId = id,
                    polarity = 1,
                    channel = "owner",
                    independenceKey = "owner:2025-10-${10 + index}",
                    weight = 1.5,
                    atMs = now - (20 - index) * dayMs,
                ),
            )
        }
        extra.forEach { db.beliefDao().insertEvidence(it.copy(memoryId = id)) }
        return id
    }

    private fun skillsDirIsEmpty(): Boolean = File(root, "skills").listFiles().isNullOrEmpty()

    @Test
    fun `a sure, supported, settled procedure is staged as a habit proposal and never installed`() = runBlocking {
        val id = habit()
        val model = FakeModel(draft())

        assertEquals(1, promotion(model).propose(now))

        assertEquals(1, model.prompts.size)
        assertTrue("the habit is in the prompt", "reviews the week" in model.prompts.single())
        val proposal = ForgeStore.listPending(root).single()
        assertEquals(ForgeProposal.KIND_HABIT, proposal.kind)
        assertEquals(ForgeProposal.STATUS_PENDING, proposal.status)
        assertEquals("weekly-review", proposal.skillName)
        assertEquals(listOf("habit:$id"), proposal.signature)
        assertTrue("the habit itself is the rationale", "reviews the week" in proposal.rationale)
        val skillMd = ForgeStore.readSkillFiles(root, proposal.id).getValue("SKILL.md")
        assertTrue(skillMd, "name: weekly-review" in skillMd)
        assertTrue("a habit skill never loads itself: $skillMd", "auto_load: false" in skillMd)
        assertTrue(skillMd, "1. List the open loops." in skillMd)
        assertTrue("nothing reached the live skills directory", skillsDirIsEmpty())
        assertTrue(BeliefMeta.has(db.beliefDao().getBelief(id)?.metaJson, HabitPromotion.PROPOSED_KEY))
    }

    @Test
    fun `only sure, supported, settled procedures qualify`() = runBlocking {
        val procedure = habit(content = "Before a trip he checks the visa rules first")
        val surest = habit(content = "Before a call he reads the last messages first", confidence = 0.95)
        // A habit from what he does already rides every reply in the self-model: no skill for it.
        habit(content = "In research chats he keeps the shorter reply", kind = "behavior", confidence = 0.95)
        habit(content = "Unsure procedure", confidence = 0.84)
        habit(content = "Two supports only", supports = 2)
        habit(content = "Changed twenty days ago", unchangedDays = 20)
        habit(content = "A plain fact about his car", kind = "fact")
        habit(content = "A muted procedure", quiet = true)
        habit(content = "An archived procedure", extraTags = "archived")
        habit(content = "A possibly outdated procedure", extraTags = "suspect:stale")
        // Three positive rows, but one moves nothing (weight 0) and one is against: two supports.
        habit(
            content = "Weakly supported procedure",
            supports = 2,
            extra = listOf(
                MemoryEvidenceEntity(memoryId = 0, polarity = 1, channel = "said", independenceKey = "said:c1", weight = 0.0, atMs = now),
                MemoryEvidenceEntity(memoryId = 0, polarity = -1, channel = "retest", independenceKey = "retest:2025-11-01", weight = 1.2, atMs = now),
            ),
        )

        val ids = promotion(FakeModel(null)).candidates(now).map { it.memoryId }

        assertEquals("the surest first", listOf(surest, procedure), ids)
    }

    @Test
    fun `at most one habit proposal a night`() = runBlocking {
        habit(content = "On Sunday evenings he reviews the week", confidence = 0.95)
        val second = habit(content = "Before a trip he checks the visa rules first", confidence = 0.9)
        val model = FakeModel(draft())

        assertEquals(1, promotion(model).propose(now))
        model.answer = draft(name = "visa-check")
        assertEquals("a second run the same night stages nothing", 0, promotion(model).propose(now + 60 * 60 * 1000))
        assertEquals("and makes no call", 1, model.prompts.size)

        assertEquals(1, promotion(model).propose(now + dayMs))
        assertTrue("the next night takes the other habit", "visa rules" in model.prompts.last())
        assertEquals(listOf("habit:$second"), ForgeStore.listPending(root).first { it.skillName == "visa-check" }.signature)
        assertTrue(skillsDirIsEmpty())
    }

    @Test
    fun `a habit already proposed is never proposed again, even after a rejection or a lost flag`() = runBlocking {
        val id = habit()
        val model = FakeModel(draft())
        assertEquals(1, promotion(model).propose(now))

        val staged = ForgeStore.listPending(root).single()
        assertTrue(ForgeApplier.reject(root, staged, decidedAtMs = now + dayMs))
        assertEquals(0, promotion(model).propose(now + 2 * dayMs))

        // The belief row lost its flag (rebuilt): the Forge history still names the habit.
        val belief = db.beliefDao().getBelief(id)!!
        db.beliefDao().upsertBelief(belief.copy(metaJson = null))
        assertEquals(0, promotion(model).propose(now + 3 * dayMs))

        assertEquals("one call in all", 1, model.prompts.size)
        assertTrue(ForgeStore.listPending(root).isEmpty())
        assertTrue(skillsDirIsEmpty())
    }

    @Test
    fun `a draft that fails the Forge checks is dropped and not asked again for a month`() = runBlocking {
        val id = habit()
        val model = FakeModel(draft(body = "Log in with Authorization: Bearer sk-live-abcdef and then plan the week."))

        assertEquals(0, promotion(model).propose(now))
        assertTrue("a credential is never staged", ForgeStore.listPending(root).isEmpty())
        assertTrue(BeliefMeta.has(db.beliefDao().getBelief(id)?.metaJson, HabitPromotion.TRIED_KEY))

        model.answer = draft()
        assertEquals("dropped tonight: not offered again soon", 0, promotion(model).propose(now + dayMs))
        assertEquals(1, model.prompts.size)
        assertEquals("a month later it is", 1, promotion(model).propose(now + 31 * dayMs))
    }

    @Test
    fun `a bad name, an oversized body, a taken name or an empty answer stage nothing`() = runBlocking {
        val answers = listOf(
            draft(name = "Weekly Review!"),
            draft(body = "x".repeat(8_193)),
            draft(name = "taken-skill"),
            "{}",
            "not json at all",
        )
        for (answer in answers) {
            val model = FakeModel(answer)
            habit(content = "Habit for answer ${answers.indexOf(answer)}")
            assertEquals(answer.take(40), 0, promotion(model, skills = setOf("taken-skill")).propose(now + answers.indexOf(answer) * dayMs))
            assertEquals(1, model.prompts.size)
        }
        assertTrue(ForgeStore.listPending(root).isEmpty())
        assertTrue(skillsDirIsEmpty())
    }

    @Test
    fun `no model tonight leaves the habit to try again tomorrow`() = runBlocking {
        val id = habit()
        val model = FakeModel(null)

        assertEquals(0, promotion(model).propose(now))
        assertFalse(BeliefMeta.has(db.beliefDao().getBelief(id)?.metaJson, HabitPromotion.TRIED_KEY))

        model.answer = draft()
        assertEquals(1, promotion(model).propose(now + dayMs))
    }

    @Test
    fun `a full review queue makes no call`() = runBlocking {
        habit()
        repeat(3) { index ->
            ForgeStore.saveProposal(
                root,
                ForgeProposal(
                    id = "0000000$index-aaaa-bbbb-cccc-dddddddddddd",
                    createdAtMs = now - 5 * dayMs,
                    title = "Other $index",
                    skillName = "other-$index",
                    description = "d",
                    rationale = "r",
                ),
                mapOf("SKILL.md" to "---\nname: other-$index\n---\nbody"),
            )
        }
        val model = FakeModel(draft())

        assertEquals(0, promotion(model).propose(now))
        assertTrue(model.prompts.isEmpty())
    }
}
