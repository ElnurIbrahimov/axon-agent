package me.rerere.rikkahub.ui.pages.stats

import android.app.Application
import android.os.Looper
import androidx.room.Room
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MessageStatsRow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Reading every stored message is the slow part of the Stats page, so a visit reuses the last read
 * until a chat changes. Room's write notices decide that: a new chat, a saved message and a reply
 * rewritten in place (same row count) all make the next visit read again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MessageStatsMemoryTest {

    private lateinit var db: AppDatabase

    // The database's own threads: Room's shared default executor is used by every test in the JVM.
    private val dbThreads = Executors.newFixedThreadPool(2)

    private val reads = AtomicInteger()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(dbThreads)
            .setTransactionExecutor(dbThreads)
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        dbThreads.shutdownNow()
    }

    @Test
    fun `a second visit with no chat change reuses the last read`() = runBlocking {
        val memory = watching()

        val first = visit(memory)
        val second = visit(memory)

        assertEquals(1, reads.get())
        assertEquals(first, second)
        assertTrue(memory.isCurrent(THIS_WEEK))
    }

    @Test
    fun `a new chat, a saved message and a rewritten reply each make the next visit read again`() = runBlocking {
        val memory = watching()
        visit(memory)

        db.conversationDao().insert(conversation("dana"))
        waitUntil { !memory.isCurrent(THIS_WEEK) }
        visit(memory)
        assertEquals(2, reads.get())
        assertTrue(memory.isCurrent(THIS_WEEK))

        val node = MessageNodeEntity(id = "n1", conversationId = "dana", nodeIndex = 0, messages = "[]", selectIndex = 0)
        db.messageNodeDao().insert(node)
        waitUntil { !memory.isCurrent(THIS_WEEK) }
        visit(memory)
        assertEquals(3, reads.get())

        // The reply's token count arrives: the row is rewritten in place, the row count stays.
        db.messageNodeDao().update(node.copy(messages = """[{"role":"assistant","usage":{"promptTokens":12}}]"""))
        waitUntil { !memory.isCurrent(THIS_WEEK) }
        visit(memory)
        assertEquals(4, reads.get())
    }

    @Test
    fun `a chat written while the read runs leaves that read not current`() = runBlocking {
        val memory = watching()

        memory.rows(THIS_WEEK) {
            memory.messagesChanged()
            rowsOf(reads.incrementAndGet())
        }

        assertFalse(memory.isCurrent(THIS_WEEK))
        visit(memory)
        assertEquals(2, reads.get())
    }

    @Test
    fun `a new week for the activity map reads again`() = runBlocking {
        val memory = watching()

        visit(memory, THIS_WEEK)
        visit(memory, "2025-08-17")

        assertEquals(2, reads.get())
        assertFalse(memory.isCurrent(THIS_WEEK))
    }

    @Test
    fun `without Room's notices every visit reads`() = runBlocking {
        val memory = MessageStatsMemory()

        visit(memory)
        visit(memory)

        assertEquals(2, reads.get())
        assertFalse(memory.isCurrent(THIS_WEEK))
    }

    private suspend fun watching(): MessageStatsMemory {
        val memory = MessageStatsMemory()
        withContext(Dispatchers.IO) { memory.watch(db) }
        return memory
    }

    private suspend fun visit(memory: MessageStatsMemory, windowStart: String = THIS_WEEK): List<MessageStatsRow> =
        memory.rows(windowStart) { rowsOf(reads.incrementAndGet()) }

    private fun rowsOf(read: Int) =
        listOf(MessageStatsRow(day = "2026-08-12", conversationId = "dana", messageCount = read))

    private fun conversation(id: String) = ConversationEntity(
        id = id,
        assistantId = "a1",
        title = id,
        nodes = "[]",
        createAt = 1_000L,
        updateAt = 1_000L,
        chatSuggestions = "[]",
        isPinned = false,
    )

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private companion object {
        const val THIS_WEEK = "2025-08-10"
    }
}
