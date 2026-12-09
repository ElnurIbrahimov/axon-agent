package me.rerere.rikkahub.ui.pages.ideas

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaOrigins
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaView
import me.rerere.rikkahub.data.ai.memory.ideas.RevivalHit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Memory plan Batch 3 - the Ideas page: ideas sorted into Active / Parked / Dropped / Realized with
 * counts, a return to an idea indented under its first time (the line in the tab of its newest
 * turn), the origin chip read from the origin, and each action handing setStatus his words.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IdeasVMTest {

    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_763_800_000_000L // 2025-11-22 08:26 UTC

    private fun idea(
        id: Int,
        status: String = IdeaStatus.ACTIVE,
        createdAt: Long = t0,
        parent: Int? = null,
        reviveIf: String? = null,
        hits: List<RevivalHit> = emptyList(),
        originType: String = IdeaOrigins.CHAT,
        originRef: String? = "conv-$id",
        watchQuestion: String? = null,
    ) = IdeaView(
        memoryId = id,
        text = "idea $id",
        status = status,
        statusReason = null,
        reviveIf = reviveIf,
        originType = originType,
        originRef = originRef,
        parentMemoryId = parent,
        createdAt = createdAt,
        revivalHits = hits,
        watchQuestion = watchQuestion,
    )

    /**
     * Saves like IdeaMemory / IdeaRevival do: a watch sets the idea's watch question, and a status
     * other than parked drops it (IdeaMemory stops the watch itself).
     */
    private class FakeSource(initial: List<IdeaView>, @Volatile var failIdeas: Boolean = false) : IdeaSource {
        @Volatile private var stored: List<IdeaView> = initial
        val statusCalls = CopyOnWriteArrayList<List<Any?>>()
        val watchCalls = CopyOnWriteArrayList<Pair<Int, Boolean>>()

        /** When set, the next read takes its snapshot and then waits for this gate. */
        @Volatile var holdNextRead: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        @Volatile var heldReads = 0

        override suspend fun ideas(): List<IdeaView> {
            if (failIdeas) error("database closed")
            val snapshot = stored
            holdNextRead?.let { gate ->
                holdNextRead = null
                heldReads++
                gate.await()
            }
            return snapshot
        }

        // Writes are one at a time, like the database's: the VM's actions run on several IO
        // threads, and an unguarded read-modify-write here lost one of two quick changes.
        override suspend fun setStatus(memoryId: Int, status: String, reason: String?, reviveIf: String?) {
            statusCalls += listOf(memoryId, status, reason, reviveIf)
            synchronized(this) {
                stored = stored.map {
                    if (it.memoryId == memoryId) it.copy(status = status, watchQuestion = it.watchQuestion.takeIf { status == IdeaStatus.PARKED }) else it
                }
            }
        }

        override suspend fun watch(memoryId: Int) = setWatch(memoryId, true)

        override suspend fun unwatch(memoryId: Int) = setWatch(memoryId, false)

        private fun setWatch(memoryId: Int, on: Boolean) {
            synchronized(this) {
                stored = stored.map { if (it.memoryId == memoryId) it.copy(watchQuestion = if (on) it.reviveIf else null) else it }
            }
            watchCalls += memoryId to on
        }
    }

    // Each test runs its VMs on its own threads and cancels them afterwards. On the shared
    // Dispatchers.IO the first load twice missed the old 5 s wait on CI (verify-fast run
    // 47583097200, nightly 47576483516): that pool also carries whatever earlier tests in the same
    // JVM left running, and these VMs were never cleared, so their own work could outlive a test.
    private val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
    private val vms = mutableListOf<IdeasVM>()

    private fun ideasVm(source: IdeaSource) = IdeasVM(source, pool).also { vms += it }

    @After
    fun stopVms() {
        vms.forEach { it.viewModelScope.cancel() }
        pool.close()
    }

    private fun IdeaGroup.ids() = rows.map { it.idea.memoryId }

    private fun List<IdeaGroup>.of(tab: IdeaTab) = single { it.tab == tab }

    private fun IdeasVM.row(tab: IdeaTab, id: Int) = state.value.groups.of(tab).rows.single { it.idea.memoryId == id }

    @Test
    fun `ideas sort into the four tabs in order, newest first, with counts`() {
        val groups = groupIdeas(
            listOf(
                idea(1, IdeaStatus.ACTIVE, createdAt = t0),
                idea(2, IdeaStatus.PARKED, createdAt = t0 + day),
                idea(3, IdeaStatus.ACTIVE, createdAt = t0 + 2 * day),
                idea(4, IdeaStatus.REALIZED, createdAt = t0 + 3 * day),
            ),
        )

        assertEquals(listOf(IdeaTab.ACTIVE, IdeaTab.PARKED, IdeaTab.ABANDONED, IdeaTab.REALIZED), groups.map { it.tab })
        assertEquals(listOf(2, 1, 0, 1), groups.map { it.count })
        assertEquals(listOf(3, 1), groups.of(IdeaTab.ACTIVE).ids())
        assertEquals(listOf(2), groups.of(IdeaTab.PARKED).ids())
        assertTrue(groups.of(IdeaTab.ABANDONED).rows.isEmpty())
        assertEquals("an unknown status still shows (as active)", listOf(9), groupIdeas(listOf(idea(9, "someday"))).of(IdeaTab.ACTIVE).ids())
        assertEquals("one card per idea", listOf(1), groupIdeas(listOf(idea(1), idea(1))).of(IdeaTab.ACTIVE).ids())
    }

    @Test
    fun `a return sits indented under its first time, in date order, in the tab of its newest turn`() {
        val first = idea(1, IdeaStatus.PARKED, createdAt = t0)
        val back = idea(2, IdeaStatus.ACTIVE, createdAt = t0 + 10 * day, parent = 1)
        val again = idea(3, IdeaStatus.ACTIVE, createdAt = t0 + 20 * day, parent = 2)
        val other = idea(4, IdeaStatus.ACTIVE, createdAt = t0 + 15 * day)
        val orphan = idea(5, IdeaStatus.PARKED, createdAt = t0 + day, parent = 99)

        val groups = groupIdeas(listOf(again, other, orphan, back, first))
        val active = groups.of(IdeaTab.ACTIVE)

        assertEquals("the line with the newest turn first, each return after its first time", listOf(1, 2, 3, 4), active.ids())
        assertEquals(listOf(0, 1, 1, 0), active.rows.map { it.depth })
        assertEquals("one idea and its returns count once", 2, active.count)
        assertEquals("a parent that is not an idea leaves it a first time", listOf(5), groups.of(IdeaTab.PARKED).ids())
        assertEquals(listOf(0), groups.of(IdeaTab.PARKED).rows.map { it.depth })

        val loop = groupIdeas(listOf(idea(7, createdAt = t0 + day, parent = 8), idea(8, createdAt = t0, parent = 7)))
        assertEquals("a parent loop shows each idea once, the earliest first", listOf(8, 7), loop.of(IdeaTab.ACTIVE).ids())
    }

    @Test
    fun `the origin chip reads the origin`() {
        assertEquals(IdeaOrigin(OriginKind.CHAT, "conv-1", t0), ideaOrigin(IdeaOrigins.CHAT, "conv-1", t0))
        assertEquals("a page's ref is its day, not a chat", IdeaOrigin(OriginKind.JOURNAL, null, t0), ideaOrigin(IdeaOrigins.JOURNAL, "2026-11-20", t0))
        assertEquals(IdeaOrigin(OriginKind.ROOM, "room-1", t0), ideaOrigin(IdeaOrigins.ROOM, "room-1", t0))
        assertEquals("another origin in a chat is that chat", IdeaOrigin(OriginKind.CHAT, "conv-2", t0), ideaOrigin("tool", "conv-2", t0))
        assertEquals("a chat with no id has a chip that opens nothing", IdeaOrigin(OriginKind.CHAT, null, t0), ideaOrigin(IdeaOrigins.CHAT, "  ", t0))
        assertNull("an unknown origin with nothing to open has no chip", ideaOrigin("extraction", null, t0))

        val hits = (1..5).map { RevivalHit(runId = "run-$it", verdict = "yes", line = "line $it", atMs = t0 + it * day) }
        val row = groupIdeas(listOf(idea(1, originType = IdeaOrigins.ROOM, originRef = "room-1", hits = hits))).of(IdeaTab.ACTIVE).rows.single()
        assertEquals(OriginKind.ROOM, row.origin?.kind)
        assertEquals("the newest hits, newest first", listOf("run-5", "run-4", "run-3"), row.hits.map { it.runId })
    }

    @Test
    fun `each action hands setStatus his words`() {
        val parked = idea(1, IdeaStatus.PARKED, reviveIf = "a cheaper GPU")
        val active = idea(2, IdeaStatus.ACTIVE)
        val source = FakeSource(listOf(parked, active))
        val vm = ideasVm(source)
        waitUntil { !vm.state.value.loading }

        vm.park(active, "  no time this month ", " after the paper is out ")
        vm.park(active, "   ", "")
        vm.abandon(parked, "someone shipped it")
        vm.revive(parked)
        vm.markRealized(active)
        waitUntil { source.statusCalls.size == 5 }

        assertEquals(
            setOf(
                listOf(2, IdeaStatus.PARKED, "no time this month", "after the paper is out"),
                // No reason said; an emptied condition is cleared ("" clears, null keeps).
                listOf(2, IdeaStatus.PARKED, null, ""),
                // Drop asks only why: the condition already set stays.
                listOf(1, IdeaStatus.ABANDONED, "someone shipped it", null),
                listOf(1, IdeaStatus.ACTIVE, null, null),
                listOf(2, IdeaStatus.REALIZED, null, null),
            ),
            source.statusCalls.toSet(),
        )
    }

    @Test
    fun `a parked idea with a condition can be watched, and the watch shows at once`() {
        val parked = idea(1, IdeaStatus.PARKED, reviveIf = "a cheaper GPU")
        val source = FakeSource(
            listOf(
                parked,
                idea(2, IdeaStatus.PARKED),
                idea(3, IdeaStatus.ACTIVE, reviveIf = "kept from when it was parked"),
                idea(4, IdeaStatus.ACTIVE, watchQuestion = "older watch"),
            ),
        )
        val vm = ideasVm(source)
        waitUntil { !vm.state.value.loading }
        assertTrue("a revival condition can be watched", vm.row(IdeaTab.PARKED, 1).canWatch)
        assertFalse("no condition, nothing to watch", vm.row(IdeaTab.PARKED, 2).canWatch)
        assertFalse("runs are checked against parked ideas only", vm.row(IdeaTab.ACTIVE, 3).canWatch)
        assertNull("a kept condition is not shown once the idea is active", vm.row(IdeaTab.ACTIVE, 3).reviveIf)
        assertEquals("a cheaper GPU", vm.row(IdeaTab.PARKED, 1).reviveIf)
        assertTrue("a watch can always be stopped", vm.row(IdeaTab.ACTIVE, 4).canWatch)

        vm.watch(parked)
        assertTrue(vm.row(IdeaTab.PARKED, 1).watching)
        waitUntil { source.watchCalls.contains(1 to true) }
        waitUntil { vm.row(IdeaTab.PARKED, 1).idea.watchQuestion != null }
        assertTrue("still watched after the reload", vm.row(IdeaTab.PARKED, 1).watching)

        vm.unwatch(parked)
        assertFalse(vm.row(IdeaTab.PARKED, 1).watching)
        waitUntil { source.watchCalls.contains(1 to false) }
    }

    @Test
    fun `leaving parked goes through setStatus alone, which stops the weekly watch`() {
        val revived = idea(1, IdeaStatus.PARKED, reviveIf = "a cheaper GPU", watchQuestion = "cheaper GPU")
        val dropped = idea(2, IdeaStatus.PARKED, reviveIf = "more data", watchQuestion = "more data")
        val realized = idea(3, IdeaStatus.PARKED, reviveIf = "a new paper", watchQuestion = "new paper")
        val unwatched = idea(4, IdeaStatus.PARKED, reviveIf = "never watched")
        val source = FakeSource(listOf(revived, dropped, realized, unwatched))
        val vm = ideasVm(source)
        waitUntil { !vm.state.value.loading }

        vm.revive(revived)
        vm.abandon(dropped, "no time")
        vm.markRealized(realized)
        vm.revive(unwatched)

        waitUntil { source.statusCalls.size == 4 }
        waitUntil { !vm.state.value.loading && vm.state.value.groups.flatMap { it.rows }.none { it.watching } }
        // IdeaMemory.setStatus stops the watch; a second unwatch from the page only logged "was not watched".
        assertTrue("the page never unwatches on its own", source.watchCalls.isEmpty())
    }

    @Test
    fun `a slow older reload never shows over a newer one`() {
        // Quick status changes each start a reload; one that read the store before a later change
        // could write after the newer reload and leave the page showing a stale "watching" idea.
        val first = idea(1, IdeaStatus.PARKED, reviveIf = "a cheaper GPU", watchQuestion = "cheaper GPU")
        val second = idea(2, IdeaStatus.PARKED, reviveIf = "more data", watchQuestion = "more data")
        val source = FakeSource(listOf(first, second))
        val vm = ideasVm(source)
        waitUntil { !vm.state.value.loading }

        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        source.holdNextRead = gate
        vm.revive(first)
        waitUntil { source.heldReads == 1 } // its reload read "1 revived, 2 still parked" and waits
        vm.revive(second)
        waitUntil { vm.state.value.groups.of(IdeaTab.ACTIVE).ids().toSet() == setOf(1, 2) }

        gate.complete(Unit)
        waitUntil { vm.viewModelScope.coroutineContext[kotlinx.coroutines.Job]!!.children.none() }

        assertEquals(setOf(1, 2), vm.state.value.groups.of(IdeaTab.ACTIVE).ids().toSet())
        assertTrue("nothing left watching", vm.state.value.groups.flatMap { it.rows }.none { it.watching })
    }

    @Test
    fun `a load that starts while the page is still being built finds its lock`() {
        // Unconfined runs the first load inside init, the way an IO thread that wins the race
        // does. Declared after init, the lock was still null then: a crash, and a page stuck
        // loading (what timed out on CI, and broke the next test with the leaked exception).
        val vm = IdeasVM(FakeSource(listOf(idea(1))), kotlinx.coroutines.Dispatchers.Unconfined).also { vms += it }
        waitUntil { !vm.state.value.loading }
        assertEquals(listOf(1), vm.state.value.groups.of(IdeaTab.ACTIVE).ids())
    }

    @Test
    fun `a failed load is an error with retry, not an empty page`() {
        val source = FakeSource(listOf(idea(1)), failIdeas = true)
        val vm = ideasVm(source)
        waitUntil { !vm.state.value.loading }
        assertTrue(vm.state.value.error)

        source.failIdeas = false
        vm.load()
        waitUntil { !vm.state.value.error }
        assertEquals(listOf(1), vm.state.value.groups.of(IdeaTab.ACTIVE).ids())
    }

    // Returns as soon as the condition holds; the deadline only bounds a real failure, so it can
    // be generous for a loaded CI host.
    private fun waitUntil(condition: suspend () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
