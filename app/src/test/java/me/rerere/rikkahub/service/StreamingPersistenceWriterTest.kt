package me.rerere.rikkahub.service

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The stream no longer waits on the database. A chunk only marks the chat dirty; a writer of its
 * own saves the newest state at most twice a second, including the last one after a pause.
 *
 * The writer runs in the test's backgroundScope, so the test body's own delays drive it.
 */
class StreamingPersistenceWriterTest {

    private val chatId = Uuid.random()

    /** One save: when it started and which version of the live chat it wrote. */
    private data class Save(val atMs: Long, val version: Int)

    private class Rig(scope: TestScope, saveMs: Long = 0L, val succeeds: Boolean = true) {
        var version = 0
        val saves = mutableListOf<Save>()

        /** Chats whose generation job is still running. */
        var generating: Set<Uuid> = emptySet()

        /** The assistant reply after the question, when the chat has one. */
        var reply: UIMessage? = null
        val written = mutableListOf<Conversation>()
        private val mutex = Mutex()
        val persistence = ChatStreamingPersistence(
            mutexFor = { mutex },
            conversationValue = { conversationId ->
                Conversation.ofId(conversationId).copy(
                    messageNodes = listOfNotNull(UIMessage.user("v$version"), reply).map(MessageNode::of),
                )
            },
            generatingSessionIds = { generating },
            persistSnapshot = { _, conversation, _ ->
                saves += Save(scope.testScheduler.currentTime, conversation.currentMessages.first().toText().drop(1).toInt())
                written += conversation
                delay(saveMs)
                succeeds
            },
            clock = { scope.testScheduler.currentTime },
            writerScope = scope.backgroundScope,
        )
    }

    @Test
    fun `a chunk only marks, the save runs off the stream`() = runTest {
        val rig = Rig(this, saveMs = 300L)
        rig.persistence.mark(chatId) // not a suspend call: the stream cannot wait on it
        assertEquals(0L, testScheduler.currentTime)
        assertTrue("nothing was written on the caller", rig.saves.isEmpty())

        runCurrent()
        assertEquals("the writer picks the mark up at once", listOf(Save(atMs = 0L, version = 0)), rig.saves)
        delay(1_000)
        assertEquals(1, rig.saves.size)
    }

    @Test
    fun `a steady stream is saved at most twice a second, and its last state after it pauses`() = runTest {
        val rig = Rig(this)
        repeat(50) {
            rig.version = it
            rig.persistence.mark(chatId)
            delay(20)
        }
        delay(2_000)

        rig.saves.zipWithNext().forEach { (a, b) -> assertTrue("saves at ${a.atMs} and ${b.atMs}", b.atMs - a.atMs >= 500L) }
        assertEquals("the first chunk is saved at once", 0L, rig.saves.first().atMs)
        assertEquals("the last chunk is saved after the stream pauses", 49, rig.saves.last().version)
        assertTrue("about two saves a second: ${rig.saves}", rig.saves.size <= 3)
    }

    @Test
    fun `a save made right before leaves the writer nothing to write`() = runTest {
        val rig = Rig(this)
        rig.persistence.mark(chatId)
        rig.persistence.persistNow(chatId) // the final save at completion
        delay(2_000)
        assertEquals(1, rig.saves.size)
    }

    @Test
    fun `a failed save is tried again on the next mark, not in a loop`() = runTest {
        val rig = Rig(this, succeeds = false)
        rig.persistence.mark(chatId)
        delay(1_000)
        assertEquals(1, rig.saves.size)

        rig.persistence.mark(chatId)
        delay(1_000)
        assertEquals(2, rig.saves.size)
    }

    @Test
    fun `a settled save while the job runs keeps a finished reply unmarked`() = runTest {
        // Continue, a resume after a drop and a long-task round save the finished reply from
        // inside the job that wrote it; that save used to mark it "interrupted" on disk.
        val rig = Rig(this)
        rig.reply = UIMessage.assistant("the whole answer")
        rig.generating = setOf(chatId)

        rig.persistence.mark(chatId)
        rig.persistence.persistNow(chatId, updateSearchIndex = true)
        assertEquals("a stream save marks the reply", "interrupted", rig.written.last().currentMessages.last().stopReason)

        rig.persistence.mark(chatId)
        rig.persistence.persistNow(chatId, updateSearchIndex = true, settled = true)
        assertNull("the settled save keeps it unmarked", rig.written.last().currentMessages.last().stopReason)
    }

    @Test
    fun `a writer woken by a settled save cannot write the interrupted copy over it`() = runBlocking {
        // Real threads: the writer runs in the gap after the settled save unlocks. It used to find
        // the marker still there (it was cleared after the lock) and save the "interrupted" copy.
        val writerThread = AtomicReference<Thread?>()
        val settledHoldsLock = CountDownLatch(1)
        val writerWrote = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "writer").also(writerThread::set) }
        val writerScope = CoroutineScope(executor.asCoroutineDispatcher())
        val written = CopyOnWriteArrayList<Conversation>()
        val live = Conversation.ofId(chatId).copy(
            messageNodes = listOf(MessageNode.of(UIMessage.user("q")), MessageNode.of(UIMessage.assistant("the whole answer"))),
        )
        val mutex = Mutex()
        val persistence = ChatStreamingPersistence(
            mutexFor = { mutex },
            conversationValue = { live },
            generatingSessionIds = { setOf(chatId) },
            persistSnapshot = { _, conversation, _ ->
                written += conversation
                if (Thread.currentThread() === writerThread.get()) writerWrote.countDown() else settledHoldsLock.countDown()
                true
            },
            clock = {
                if (Thread.currentThread() === writerThread.get()) {
                    // The writer starts its save only once the settled save holds the lock.
                    settledHoldsLock.await(2, TimeUnit.SECONDS)
                } else if (settledHoldsLock.count == 0L) {
                    // The settled save has unlocked: give the writer its chance in the gap.
                    writerWrote.await(1, TimeUnit.SECONDS)
                }
                0L
            },
            writerScope = writerScope,
        )
        try {
            persistence.mark(chatId) // saveSettledState's mark wakes the writer
            persistence.persistNow(chatId, updateSearchIndex = true, settled = true)
        } finally {
            writerScope.cancel()
            executor.shutdown()
        }
        assertNull(
            "the copy on disk is the settled one: ${written.map { it.currentMessages.last().stopReason }}",
            written.last().currentMessages.last().stopReason,
        )
    }

    @Test
    fun `without a writer scope a mark saves nothing by itself`() = runTest {
        val saves = mutableListOf<Conversation>()
        val persistence = ChatStreamingPersistence(
            mutexFor = { Mutex() },
            conversationValue = { Conversation.ofId(it) },
            generatingSessionIds = { emptySet() },
            persistSnapshot = { _, conversation, _ -> saves += conversation; true },
            clock = { testScheduler.currentTime },
        )
        persistence.mark(chatId)
        delay(1_000)
        assertTrue(saves.isEmpty())
        persistence.persistNow(chatId)
        assertEquals(1, saves.size)
    }
}
