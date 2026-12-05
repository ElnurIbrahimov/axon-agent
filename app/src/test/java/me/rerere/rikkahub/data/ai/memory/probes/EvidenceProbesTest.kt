package me.rerere.rikkahub.data.ai.memory.probes

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.phone.CalendarInstance
import me.rerere.rikkahub.data.phone.CallRecord
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.PhoneRecords
import me.rerere.rikkahub.data.phone.SmsRecord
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
 * Plan 1.6 - the probes a re-test runs against what really happened. Matching folds the owner's
 * three languages ("Bakı" is "bakı" is "Baki"); a missing permission is "I wasn't watching"
 * (coverage 0), never "it did not happen".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EvidenceProbesTest {

    private fun keywords(vararg words: String): JsonObject = buildJsonObject {
        putJsonArray("keywords") { words.forEach { add(JsonPrimitive(it)) } }
    }

    @Test
    fun `chat_topic folds Bakı and bakı`() = runBlocking {
        val hit = ChatTopicProbe { listOf("Nothing much today", "Sabah bakıya uçuram") }.check(keywords("Bakı"), 0L..10L)
        assertEquals(true, hit.outcome)
        assertEquals(1.0, hit.coverage, 0.0)
        val typed = ChatTopicProbe { listOf("I was in Bakı last week") }.check(keywords("baki"), 0L..10L)
        assertEquals(true, typed.outcome)
        val miss = ChatTopicProbe { listOf("Berlin is cold") }.check(keywords("Bakı"), 0L..10L)
        assertEquals(false, miss.outcome)
        assertEquals(1.0, miss.coverage, 0.0)
        // A short keyword must be the whole word: Ali is not Alina.
        assertFalse(ChatTopicProbe.mentions("alina called", "ali"))
        assertTrue(ChatTopicProbe.mentions("ali called", "ali"))
        assertEquals(0.0, ChatTopicProbe { emptyList() }.check(JsonObject(emptyMap()), 0L..10L).coverage, 0.0)
    }

    private fun user(text: String, origin: String? = null, at: LocalDateTime? = null) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        appOrigin = origin,
    ).let { if (at != null) it.copy(createdAt = at) else it }

    private fun assistant(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    private fun chat(title: String, vararg messages: UIMessage, ephemeral: Boolean = false) = Conversation(
        assistantId = kotlin.uuid.Uuid.random(),
        title = title,
        messageNodes = messages.map { it.toMessageNode() },
        isEphemeral = ephemeral,
    )

    @Test
    fun `only his own words in the window count`() {
        val now = System.currentTimeMillis()
        val window = (now - 3_600_000)..(now + 3_600_000)
        val chats = listOf(
            chat(
                "Trip",
                user("Flying to Bakı on Friday"),
                assistant("Bakı is lovely"),
                user("Run the daily digest", origin = "scheduled_job"),
                user("Old Bakı plans", at = LocalDateTime(2020, 1, 1, 9, 0)),
            ),
            chat("Secret", user("Bakı in incognito"), ephemeral = true),
            chat("[Scheduled] Digest", user("Bakı from a job")),
            chat("[Telegram 42]", user("Bakı from someone on Telegram")),
        )
        assertEquals(listOf("Flying to Bakı on Friday"), ownerMessagesIn(chats, window))
    }

    @Test
    fun `commitment_done reads the ledger`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.commitmentDao()
            dao.upsert(CommitmentEntity(id = "done", text = "Send the draft", status = "done", createdAt = 1, updatedAt = 2))
            dao.upsert(CommitmentEntity(id = "dropped", text = "Call the bank", status = "dropped", createdAt = 1, updatedAt = 2))
            dao.upsert(CommitmentEntity(id = "late", text = "Book tickets", status = "open", dueAt = 100, createdAt = 1, updatedAt = 2))
            dao.upsert(CommitmentEntity(id = "open", text = "Read the paper", status = "open", createdAt = 1, updatedAt = 2))
            val probe = CommitmentDoneProbe(dao)
            fun id(value: String) = buildJsonObject { put("id", value) }

            assertEquals(true, probe.check(id("done"), 0L..1_000L).outcome)
            assertEquals(false, probe.check(id("dropped"), 0L..1_000L).outcome)
            assertEquals(false, probe.check(id("late"), 0L..1_000L).outcome)
            val open = probe.check(id("open"), 0L..1_000L)
            assertNull(open.outcome)
            assertEquals(1.0, open.coverage, 0.0)
            assertEquals(0.0, probe.check(id("gone"), 0L..1_000L).coverage, 0.0)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a missing permission means not watching`() = runBlocking {
        val phone = PhoneRecords(RuntimeEnvironment.getApplication())
        val contact = buildJsonObject { put("contact", "İlqar") }
        for (probe in listOf(CallWithProbe(phone), SmsWithProbe(phone))) {
            val result = probe.check(contact, 0L..1_000L)
            assertNull(result.outcome)
            assertEquals(0.0, result.coverage, 0.0)
        }
        val event = buildJsonObject {
            put("title", "Dentist")
            put("begin_ms", 500L)
        }
        assertEquals(0.0, CalendarKeptProbe(phone).check(event, 0L..1_000L).coverage, 0.0)
    }

    @Test
    fun `contacts match whole names folded, or the end of the number`() {
        assertTrue(PhoneRecords.contactMatches("ilqar", "İlqar Həsənov", null))
        assertTrue(PhoneRecords.contactMatches("Şəbnəm", "Sebnem", null))
        assertFalse(PhoneRecords.contactMatches("Ali", "Alina", null))
        assertTrue(PhoneRecords.contactMatches("+994 50 123 45 67", null, "0501234567"))
        assertFalse(PhoneRecords.contactMatches("+994 50 123 45 67", null, "0507654321"))
    }

    private class FakePhone(
        private val calls: List<CallRecord> = emptyList(),
        private val sms: List<SmsRecord> = emptyList(),
        private val calendar: List<CalendarInstance> = emptyList(),
    ) : PhoneRecordSource {
        override fun callsBetween(fromMs: Long, toMs: Long, limit: Int) = calls.filter { it.atMs in fromMs..toMs }
        override fun smsBetween(fromMs: Long, toMs: Long, limit: Int) = sms.filter { it.atMs in fromMs..toMs }
        override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int) = calendar.filter { it.beginMs in fromMs..toMs }
    }

    @Test
    fun `call, sms and calendar probes read the shared records`() = runBlocking {
        val phone = FakePhone(
            calls = listOf(CallRecord("0501234567", "İlqar", PhoneRecords.OUT, atMs = 500, durationS = 60)),
            sms = listOf(SmsRecord("0501234567", null, PhoneRecords.IN, atMs = 600)),
            calendar = listOf(
                CalendarInstance("Dentist (Dr. Aliyev)", beginMs = 700, endMs = 800, canceled = false),
                CalendarInstance("Gym", beginMs = 750, endMs = 800, canceled = true),
            ),
        )
        fun params(contact: String, dir: String) = buildJsonObject {
            put("contact", contact)
            put("dir", dir)
        }
        assertEquals(true, CallWithProbe(phone).check(params("ilqar", "out"), 0L..1_000L).outcome)
        assertEquals(false, CallWithProbe(phone).check(params("ilqar", "in"), 0L..1_000L).outcome)
        assertEquals(true, SmsWithProbe(phone).check(params("+994501234567", "any"), 0L..1_000L).outcome)
        fun event(title: String) = buildJsonObject {
            put("title", title)
            put("begin_ms", 700L)
        }
        assertEquals(true, CalendarKeptProbe(phone).check(event("dentist"), 0L..1_000L).outcome)
        assertEquals(false, CalendarKeptProbe(phone).check(event("Gym"), 0L..1_000L).outcome)
        assertEquals(false, CalendarKeptProbe(phone).check(event("Haircut"), 0L..1_000L).outcome)
        // Its time has not come yet.
        assertNull(CalendarKeptProbe(phone).check(event("dentist"), 0L..600L).outcome)
    }
}
