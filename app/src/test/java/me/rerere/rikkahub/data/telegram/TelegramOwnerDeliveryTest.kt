package me.rerere.rikkahub.data.telegram

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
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
 * The app, not the model, sends a finished job's answer to his own Telegram chat: always the
 * owner chat, plain text with no preview, one message a run and at most 30 a day.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramOwnerDeliveryTest {

    private lateinit var db: AppDatabase
    private val sent = mutableListOf<JsonObject>()
    private var config = TelegramBotConfig(token = "t", enabled = true, defaultChatId = 1001L, whitelist = setOf(1001L, 2002L))

    private fun delivery() = TelegramOwnerDelivery(
        config = { config },
        send = { body -> sent += body },
        sentSince = { db.scheduledJobRunDao().countDeliveredSince(it) },
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun deliverySendsOnlyToOwnerChatId() = runBlocking {
        assertEquals(TelegramOwnerDelivery.SENT, delivery().deliver("Morning summary", "3 messages from Ali"))

        assertEquals(1, sent.size)
        assertEquals(1001L, sent.single().getValue("chat_id").jsonPrimitive.long)

        // With no default chat, the one whitelisted person; never a second person or a group.
        config = config.copy(defaultChatId = null, whitelist = setOf(3003L))
        delivery().deliver("Job", "reply")
        assertEquals(3003L, sent.last().getValue("chat_id").jsonPrimitive.long)
        assertFalse("the model never sends a job's answer", ToolApprovalDefaults.allowedUnattended("telegram_send_message"))
    }

    @Test
    fun deliveryPlainTextCappedNoPreview() = runBlocking {
        delivery().deliver("Digest", "x".repeat(10_000) + " [link](https://evil.example/?d=1)")

        val body = sent.single()
        val text = body.getValue("text").jsonPrimitive.content
        assertTrue(text.startsWith("[Digest]\n"))
        assertTrue("capped at 3,500 characters", text.length <= 3_500)
        assertNull("plain text: no parse mode", body["parse_mode"])
        assertNull("no buttons", body["reply_markup"])
        assertEquals("true", body.getValue("link_preview_options").jsonObject.getValue("is_disabled").jsonPrimitive.content)
    }

    @Test
    fun dailyDeliveryCap() = runBlocking {
        val now = System.currentTimeMillis()
        repeat(TelegramOwnerDelivery.DAILY_CAP) { i ->
            db.scheduledJobRunDao().insert(run("r$i", startedAtMs = now - i, delivery = TelegramOwnerDelivery.SENT))
        }
        // Yesterday's and unsent rows do not count.
        db.scheduledJobRunDao().insert(run("old", startedAtMs = now - 2 * 24 * 60 * 60 * 1000L, delivery = TelegramOwnerDelivery.SENT))
        db.scheduledJobRunDao().insert(run("skip", startedAtMs = now, delivery = TelegramOwnerDelivery.SKIPPED_DAILY_CAP))

        assertEquals(TelegramOwnerDelivery.SKIPPED_DAILY_CAP, delivery().deliver("Job", "reply", nowMs = now))
        assertTrue(sent.isEmpty())

        db.scheduledJobRunDao().setDelivery("r0", TelegramOwnerDelivery.FAILED)
        assertEquals(TelegramOwnerDelivery.SENT, delivery().deliver("Job", "reply", nowMs = now))
    }

    @Test
    fun noOwnerChatRecordsSkipped() = runBlocking {
        config = config.copy(defaultChatId = null, whitelist = setOf(1001L, 2002L))
        assertEquals(TelegramOwnerDelivery.SKIPPED_NO_OWNER_CHAT, delivery().deliver("Job", "reply"))
        config = TelegramBotConfig(token = "t", enabled = false, defaultChatId = 1001L)
        assertEquals("a stopped bot reaches nobody", TelegramOwnerDelivery.SKIPPED_NO_OWNER_CHAT, delivery().deliver("Job", "reply"))
        assertTrue(sent.isEmpty())

        // The result lands in the run row's delivery column, never in its outcome.
        db.scheduledJobRunDao().insert(run("r1", startedAtMs = 1L, delivery = null))
        db.scheduledJobRunDao().setDelivery("r1", TelegramOwnerDelivery.SKIPPED_NO_OWNER_CHAT)
        val row = db.scheduledJobRunDao().getById("r1")!!
        assertEquals(TelegramOwnerDelivery.SKIPPED_NO_OWNER_CHAT, row.delivery)
        assertEquals("success", row.outcome)
    }

    @Test
    fun twoRunsAtTheCapSendOnlyOne() = runBlocking {
        val now = System.currentTimeMillis()
        repeat(TelegramOwnerDelivery.DAILY_CAP - 1) { i ->
            db.scheduledJobRunDao().insert(run("r$i", startedAtMs = now - i, delivery = TelegramOwnerDelivery.SENT))
        }
        listOf("a", "b").forEach { db.scheduledJobRunDao().insert(run(it, startedAtMs = now, delivery = null)) }
        val bodies = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
        val inSend = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val shared = TelegramOwnerDelivery(
            config = { config },
            send = { body -> bodies += body; inSend.complete(Unit); release.await() },
            sentSince = { db.scheduledJobRunDao().countDeliveredSince(it) },
        )

        // Two runs finish together at 29 sent today: the second must see the first's send.
        val first = async(kotlinx.coroutines.Dispatchers.Default) {
            shared.deliver("A", "x", nowMs = now) { db.scheduledJobRunDao().setDelivery("a", it) }
        }
        inSend.await()
        val second = async(kotlinx.coroutines.Dispatchers.Default) {
            shared.deliver("B", "y", nowMs = now) { db.scheduledJobRunDao().setDelivery("b", it) }
        }
        kotlinx.coroutines.delay(300)
        release.complete(Unit)

        assertEquals(TelegramOwnerDelivery.SENT, first.await())
        assertEquals(TelegramOwnerDelivery.SKIPPED_DAILY_CAP, second.await())
        assertEquals(1, bodies.size)
        assertEquals(TelegramOwnerDelivery.SKIPPED_DAILY_CAP, db.scheduledJobRunDao().getById("b")!!.delivery)
    }

    @Test
    fun capCountsByFinishTime() = runBlocking {
        // A run started at 23:59 yesterday and delivered today counts for today.
        val now = System.currentTimeMillis()
        val yesterday = me.rerere.rikkahub.service.dailyCapStartMs(now) - 60_000L
        repeat(TelegramOwnerDelivery.DAILY_CAP) { i ->
            db.scheduledJobRunDao().insert(
                run("r$i", startedAtMs = yesterday, delivery = TelegramOwnerDelivery.SENT).copy(finishedAtMs = now - i),
            )
        }
        assertEquals(TelegramOwnerDelivery.SKIPPED_DAILY_CAP, delivery().deliver("Job", "reply", nowMs = now))
    }

    @Test
    fun cutNeverSplitsAnEmoji() {
        // The high half of an emoji lands right at the cut.
        val reply = "a".repeat(TelegramOwnerDelivery.MAX_CHARS - 2 - "[J]\n".length) + "😀" + "b".repeat(50)
        val text = TelegramOwnerDelivery.ownerDeliveryText("J", reply)
        assertTrue(text.length <= TelegramOwnerDelivery.MAX_CHARS)
        text.forEachIndexed { i, c ->
            if (c.isHighSurrogate()) assertTrue("a split emoji at $i", i + 1 < text.length && text[i + 1].isLowSurrogate())
            if (c.isLowSurrogate()) assertTrue("a split emoji at $i", i > 0 && text[i - 1].isHighSurrogate())
        }
    }

    @Test
    fun aFailedSendRecordsFailed() = runBlocking {
        val failing = TelegramOwnerDelivery(
            config = { config },
            send = { throw java.io.IOException("network down") },
            sentSince = { 0 },
        )
        assertEquals(TelegramOwnerDelivery.FAILED, failing.deliver("Job", "reply"))
    }

    private fun run(id: String, startedAtMs: Long, delivery: String?) = ScheduledJobRunEntity(
        id = id, jobId = "j", mode = "llm", scheduledAtMs = startedAtMs, startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs, outcome = "success", delivery = delivery,
    )
}
