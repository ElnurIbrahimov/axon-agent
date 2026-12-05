package me.rerere.rikkahub.ui.pages.today

import android.app.Application
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevivalCard
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan Batch 3 - the Today card "A new paper may revive an idea": at most once a day, a hit
 * seen once never comes back on a later day, Dismiss and Revive put it away for today, Revive makes
 * the idea active, and "Fewer of these?" turns only this card off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayIdeaCardTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val dayMs = 24L * 60 * 60 * 1000
    private var now = 1_763_800_000_000L // 2025-11-22 08:26 UTC

    private val card = IdeaRevivalCard(
        memoryId = 4,
        ideaText = "Train the router on synthetic ARC grids",
        line = "A new paper shows synthetic grids transfer to held-out tasks.",
        runId = "run-1",
    )

    /** Like IdeaRevival.pendingCard: a hit handed out is seen; it stays for its day, never later. */
    private class FakeSource(private val hits: MutableList<IdeaRevivalCard>) : IdeaCardSource {
        private var shown: Pair<IdeaRevivalCard, String>? = null
        val revived = mutableListOf<IdeaRevivalCard>()
        var reads = 0

        override suspend fun pending(nowMs: Long): IdeaRevivalCard? {
            reads++
            val day = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate().toString()
            shown?.takeIf { it.second == day }?.let { return it.first }
            val next = hits.removeFirstOrNull() ?: return null
            shown = next to day
            return next
        }

        override suspend fun revive(card: IdeaRevivalCard) {
            revived += card
        }
    }

    private fun ideaCard(source: IdeaCardSource) = TodayIdeaCard(context, source, clock = { now }, zone = ZoneOffset.UTC)

    @Test
    fun `the card shows once a day and Dismiss puts it away until a new hit tomorrow`() = runBlocking {
        val next = IdeaRevivalCard(memoryId = 5, ideaText = "A second idea", line = "Another paper.", runId = "run-2")
        val source = FakeSource(mutableListOf(card, next))
        val today = ideaCard(source)
        assertEquals(card, today.load().card)
        assertEquals("the same card all of its day", card, today.load().card)

        today.dismiss()
        now += 2 * 60 * 60 * 1000L
        assertNull("dismissed today: not again today", today.load().card)

        now += dayMs
        assertEquals("a seen hit never returns; the next one does", next, today.load().card)
    }

    @Test
    fun `a seen hit is not shown again on a later day`() = runBlocking {
        val today = ideaCard(FakeSource(mutableListOf(card)))
        assertEquals(card, today.load().card)

        now += dayMs
        assertNull(today.load().card)
    }

    @Test
    fun `Revive makes the idea active and puts the card away for today`() = runBlocking {
        val source = FakeSource(mutableListOf(card))
        val today = ideaCard(source)
        today.load()

        today.revive(card)

        assertEquals(listOf(card), source.revived)
        assertTrue(today.doneToday())
        assertNull(today.load().card)
    }

    @Test
    fun `Open report is an answer and leaves the card up`() = runBlocking {
        val today = ideaCard(FakeSource(mutableListOf(card)))
        assertEquals(card, today.load().card)

        today.opened()

        assertEquals(card, today.load().card)
        assertFalse(today.doneToday())
        assertEquals(0, ProactiveFeedback.ignoredDays(context, ProactiveFeedback.IDEA_REVIVAL))
    }

    @Test
    fun `five days shown with no answer asks Fewer of these, and yes turns only this card off`() = runBlocking {
        val source = FakeSource(MutableList(10) { i -> IdeaRevivalCard(memoryId = i, ideaText = "idea $i", line = "line $i", runId = "run-$i") })
        val today = ideaCard(source)
        repeat(ProactiveFeedback.IGNORES_BEFORE_ASKING - 1) {
            assertFalse(today.load().askFewer)
            now += dayMs
        }
        assertTrue(today.load().askFewer)

        ProactiveFeedback.decide(context, ProactiveFeedback.IDEA_REVIVAL, fewer = true)
        now += dayMs
        val readsBefore = source.reads

        assertNull(today.load().card)
        assertEquals("a muted card is not even read", readsBefore, source.reads)
        assertFalse("the other cards stay", ProactiveFeedback.isMuted(context, ProactiveFeedback.CHECK_THIS))
    }

    @Test
    fun `no waiting hit, no card, and nothing counts as shown`() = runBlocking {
        val today = ideaCard(FakeSource(mutableListOf()))

        assertNull(today.load().card)
        assertNull(ProactiveFeedback.lastShownDay(context, ProactiveFeedback.IDEA_REVIVAL))
    }
}
