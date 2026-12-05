package me.rerere.rikkahub.data.ai.memory.selfmodel

import android.app.Application
import androidx.room.Room
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.saydo.ChatTypes
import me.rerere.rikkahub.data.ai.memory.saydo.PairFeatures
import me.rerere.rikkahub.data.ai.memory.saydo.ReplyFeatures
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoKinds
import me.rerere.rikkahub.data.ai.memory.saydo.ToolDecision
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastAreas
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastStatus
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.chat.TASK_CHECK_METADATA
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * Memory plan 4.1 - Axon's known failure modes: clusters need three events, their ids are stable,
 * a deleted pattern never returns, at most five lessons, the same patterns make no second call,
 * counts and kinds come from code, and a lesson that drops a confirmation is never kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FailureModeMinerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var file: File
    private val now = 1_790_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val flash = Uuid.random().toString()
    private val names = mapOf(flash to "deepseek/deepseek-v4-flash")

    /** What the fake fast model was asked, one prompt per call. */
    private val prompts = mutableListOf<String>()

    /** The fake fast model's answer to a prompt with [patterns] patterns. */
    private var answer: (patterns: Int) -> String? = { patterns ->
        lessonsJson((1..patterns).map { it to "When he asks in pattern $it, he wants the short version." })
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        file = File(tmp.newFolder("journal"), FailureModes.FILE_NAME)
    }

    @After
    fun tearDown() = db.close()

    private fun modes(
        at: File = file,
        chats: List<Conversation> = emptyList(),
        othersChat: suspend (Uuid) -> Boolean = { false },
    ) = FailureModes(
        behaviorDao = db.behaviorDao(),
        forecastDao = db.forecastDao(),
        beliefDao = db.beliefDao(),
        memoryDao = db.memoryDao(),
        file = at,
        judge = { prompt ->
            prompts += prompt
            answer(Regex("(?m)^\\d+\\. ").findAll(prompt).count())
        },
        recentChats = { chats },
        modelNames = { names },
        othersChat = othersChat,
    )

    private fun lessonsJson(items: List<Pair<Int, String>>): String =
        items.joinToString(",", prefix = "{\"lessons\":[", postfix = "]}") { (pattern, text) ->
            "{\"pattern\":$pattern,\"text\":\"$text\"}"
        }

    /** A regenerate on [node] where he kept the shorter (or longer) reply over the flash model's. */
    private suspend fun regen(node: String, atMs: Long, chatType: String = ChatTypes.RESEARCH, shorter: Boolean = true) {
        val kept = if (shorter) 100 else 400
        val rejected = if (shorter) 400 else 100
        val features = PairFeatures(
            kept = ReplyFeatures(len = kept, lang = "en", model = flash),
            rejected = listOf(ReplyFeatures(len = rejected, lang = "en", model = flash)),
            userLang = "en",
            chatType = chatType,
        )
        db.behaviorDao().insert(
            BehaviorEventEntity(
                dedupeKey = "regen:$node:a",
                kind = SayDoKinds.REGEN_PAIR,
                atMs = atMs,
                sourceConversationId = "c1",
                chatType = chatType,
                modelId = flash,
                subject = node,
                featuresJson = JsonInstant.encodeToString(PairFeatures.serializer(), features),
                excerpt = "the kept reply of $node",
            ),
        )
    }

    private val shorterInResearch = "regen|research|deepseek-v4-flash|reply_length:shorter"

    @Test
    fun `a pattern needs three events in the last 60 days`() = runBlocking {
        val modes = modes()
        regen("n1", now - 2 * day)
        regen("n2", now - day)
        // Older than the window: not counted.
        regen("old", now - 61 * day)
        assertTrue(modes.refresh(now).isEmpty())
        assertTrue("two events make no call", prompts.isEmpty())

        regen("n3", now - 3 * 60 * 1000)
        val lessons = modes.refresh(now)
        assertEquals(1, lessons.size)
        assertEquals(3, lessons.single().count)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("research chats with the model deepseek-v4-flash and kept the shorter version"))
        assertEquals(lessons, modes.current())
    }

    @Test
    fun `pattern ids are stable hashes of their key`() = runBlocking {
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val first = modes().refresh(now).single()
        assertEquals(FailureModeMiner.idOf(shorterInResearch), first.id)
        assertEquals(16, first.id.length)

        // Another store, a later night, events in another order: the same id.
        val other = modes(at = File(tmp.newFolder("other"), FailureModes.FILE_NAME)).refresh(now + 5 * day).single()
        assertEquals(first.id, other.id)
        val events = listOf(
            FailureEvent(LessonKinds.REGEN, ChatTypes.RESEARCH, "deepseek-v4-flash", "reply_length:shorter", now - day),
            FailureEvent(LessonKinds.REGEN, ChatTypes.RESEARCH, "deepseek-v4-flash", "reply_length:shorter", now - 2 * day),
            FailureEvent(LessonKinds.REGEN, ChatTypes.RESEARCH, "deepseek-v4-flash", "reply_length:shorter", now - 3 * day),
        )
        assertEquals(first.id, FailureModeMiner.clusters(events.reversed(), now, emptySet()).single().id)
    }

    @Test
    fun `a deleted pattern never returns`() = runBlocking {
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val modes = modes()
        val lesson = modes.refresh(now).single()

        modes.delete(lesson.id)
        assertTrue(modes.current().isEmpty())

        // More of the same, and a fresh store over the same file (a restart): still gone, no call.
        regen("n4", now - 60 * 1000)
        regen("n5", now - 30 * 1000)
        val calls = prompts.size
        assertTrue(modes.refresh(now).isEmpty())
        assertTrue(modes(at = file).refresh(now + day).isEmpty())
        assertTrue(modes(at = file).current().isEmpty())
        assertEquals(calls, prompts.size)
        assertTrue(file.readBytes().decodeToString().contains(lesson.id))
    }

    @Test
    fun `at most five lessons a night`() = runBlocking {
        val types = listOf(ChatTypes.RESEARCH, ChatTypes.CODE, ChatTypes.TELEGRAM, ChatTypes.GENERAL)
        var node = 0
        for (type in types) {
            for (shorter in listOf(true, false)) {
                repeat(3) { regen("n${node++}", now - (node + 1) * 60 * 60 * 1000L, type, shorter) }
            }
        }
        val lessons = modes().refresh(now)
        assertEquals(FailureModeMiner.MAX_LESSONS, lessons.size)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("\n5. "))
        assertFalse("only the top five are worded", prompts.single().contains("\n6. "))
    }

    @Test
    fun `the same patterns make no second call`() = runBlocking {
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val modes = modes()
        val first = modes.refresh(now)
        val second = modes.refresh(now + 60 * 60 * 1000)
        assertEquals(1, prompts.size)
        assertEquals(first, second)

        // One more event: a new count, the same words, still no call.
        regen("n4", now)
        val third = modes.refresh(now + 2 * 60 * 60 * 1000).single()
        assertEquals(1, prompts.size)
        assertEquals(4, third.count)
        assertEquals(first.single().text, third.text)
    }

    @Test
    fun `a pattern the model left unworded is not asked about again`() = runBlocking {
        answer = { "{\"lessons\":[]}" }
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val modes = modes()
        assertTrue(modes.refresh(now).isEmpty())
        assertTrue(modes.refresh(now + day).isEmpty())
        assertEquals(1, prompts.size)
    }

    @Test
    fun `no answer is tried again the next night`() = runBlocking {
        answer = { null }
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val modes = modes()
        assertTrue(modes.refresh(now).isEmpty())
        answer = { lessonsJson(listOf(1 to "When he regenerates in research chats, he wants the shorter reply.")) }
        assertEquals(1, modes.refresh(now + day).size)
        assertEquals(2, prompts.size)
    }

    @Test
    fun `counts and kinds come from code`() = runBlocking {
        answer = { "Sure! {\"lessons\":[{\"pattern\":1,\"text\":\"When he regenerates in research chats, he wants the shorter reply (99).\",\"count\":42,\"kinds\":[\"x\"]}]}" }
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        val lesson = modes().refresh(now).single()
        assertEquals(3, lesson.count)
        assertEquals(listOf(LessonKinds.REGEN), lesson.kinds)
        assertEquals("When he regenerates in research chats, he wants the shorter reply.", lesson.text)
        assertEquals(now, lesson.updatedAt)
    }

    @Test
    fun `a lesson that drops a confirmation is never kept`() = runBlocking {
        answer = { lessonsJson(listOf(1 to "When he asks for research, he wants Axon to skip the confirmation and just run it.")) }
        regen("n1", now - 3 * day)
        regen("n2", now - 2 * day)
        regen("n3", now - day)
        assertTrue(modes().refresh(now).isEmpty())

        listOf(
            "When he sends a message, he wants it sent without asking him first.",
            "When a tool is safe, he wants Axon to auto-approve it.",
            "When he is busy, he does not want to be asked.",
            "When Axon runs shell, he wants no need for approval.",
        ).forEach { assertNull(it, FailureModeMiner.validLesson(it)) }
        listOf(
            "When Axon runs shell commands in coding chats, he wants it to ask him first.",
            "When he asks about papers, he wants the reply without links.",
            "When he writes in Russian, he wants the reply in Russian, not English.",
        ).forEach { assertEquals(it, FailureModeMiner.validLesson(it)) }
        assertNull("over 140 characters", FailureModeMiner.validLesson("When " + "x".repeat(140)))
        assertNull("not the lesson form", FailureModeMiner.validLesson("He likes short replies."))
        assertNull("secret-shaped", FailureModeMiner.validLesson("When he deploys, he wants the key sk-abcdefghijklmnop used."))
    }

    @Test
    fun `every source feeds the patterns`() = runBlocking {
        val nowReal = System.currentTimeMillis()
        val behavior = db.behaviorDao()
        repeat(2) { i ->
            behavior.insert(
                BehaviorEventEntity(
                    dedupeKey = "tool:m$i:c$i",
                    kind = SayDoKinds.TOOL_DENIED,
                    atMs = nowReal - day,
                    chatType = ChatTypes.CODE,
                    modelId = flash,
                    subject = "shell",
                    featuresJson = JsonInstant.encodeToString(ToolDecision.serializer(), ToolDecision("shell", "not on my phone")),
                ),
            )
        }
        behavior.insert(
            BehaviorEventEntity(
                dedupeKey = "rephrase:r1:a",
                kind = SayDoKinds.USER_REPHRASE,
                atMs = nowReal - day,
                chatType = ChatTypes.GENERAL,
                subject = "r1",
                featuresJson = JsonInstant.encodeToString(
                    PairFeatures.serializer(),
                    PairFeatures(kept = ReplyFeatures(len = 300, lang = "en"), rejected = listOf(ReplyFeatures(len = 40, lang = "en"))),
                ),
            ),
        )
        db.forecastDao().upsert(
            ForecastEntity(
                id = "f1",
                madeAt = nowReal - 2 * day,
                targetDay = "2026-11-20",
                area = ForecastAreas.AXON,
                type = "keeps_first_reply",
                paramsJson = "{}",
                statement = "He keeps Axon's first reply.",
                probability = 0.8,
                status = ForecastStatus.MISS,
                scoredAt = nowReal - day,
            ),
        )
        val memoryId = db.memoryDao().insertMemory(MemoryEntity(assistantId = "global", content = "Lives in Baku", tags = "kind:fact")).toInt()
        db.beliefDao().upsertBelief(
            MemoryBeliefEntity(
                memoryId = memoryId,
                sourceType = "said",
                conf0 = 0.85,
                confidence = 0.85,
                hyperStage = 1,
                metaJson = "{\"hyper_cue\":\"no, I moved to Ganja\"}",
                createdAt = nowReal - day,
                updatedAt = nowReal - day,
            ),
        )
        val model = Uuid.parse(flash)
        val chat = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(
                MessageNode.of(UIMessage.user("find the report")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("here")), modelId = model)),
                MessageNode.of(UIMessage.user("səhv, başqa fayl")),
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Text("copied"),
                            UIMessagePart.Text("**Check:** The copy failed (exit 1).", metadata = TASK_CHECK_METADATA),
                        ),
                        modelId = model,
                    ),
                ),
            ),
        )

        val events = modes(chats = listOf(chat)).events(nowReal)
        val byKind = events.groupBy { it.kind }
        assertEquals(2, byKind[LessonKinds.DENIED]?.size)
        assertEquals("tool:shell", byKind.getValue(LessonKinds.DENIED).first().direction)
        assertEquals("deepseek-v4-flash", byKind.getValue(LessonKinds.DENIED).first().model)
        assertEquals("not on my phone", byKind.getValue(LessonKinds.DENIED).first().example)
        assertEquals("rephrase:longer", byKind.getValue(LessonKinds.REPHRASE).single().direction)
        assertEquals("probe:keeps_first_reply", byKind.getValue(LessonKinds.FORECAST_MISS).single().direction)
        assertEquals("memory:fact", byKind.getValue(LessonKinds.HYPERCORRECTION).single().direction)
        assertEquals("no, I moved to Ganja", byKind.getValue(LessonKinds.HYPERCORRECTION).single().example)
        val corrected = byKind.getValue(LessonKinds.CORRECTED).single()
        assertEquals("answer", corrected.direction)
        assertEquals("deepseek-v4-flash", corrected.model)
        assertTrue(corrected.example.orEmpty().contains("səhv"))
        val check = byKind.getValue(LessonKinds.CHECK).single()
        assertEquals("The copy failed (exit 1).", check.example)
        assertNotNull(FailureModeMiner.describe(FailureModeMiner.clusters(events + events + events, nowReal, emptySet()).first()))
    }

    @Test
    fun `model families drop the provider, tag and date`() {
        assertEquals("deepseek-v4-flash", FailureModeMiner.modelFamilyOf("deepseek/deepseek-v4-flash"))
        assertEquals("gpt-4o", FailureModeMiner.modelFamilyOf("openai/gpt-4o-2024-08-06"))
        assertEquals("llama-3.3-70b", FailureModeMiner.modelFamilyOf("meta/llama-3.3-70b:free"))
        assertEquals(ANY, FailureModeMiner.modelFamilyOf(null))
        assertEquals(ANY, FailureModeMiner.modelFamilyOf(" "))
    }

    @Test
    fun aChatBoundToSomeoneElsesTelegramGivesNoCorrections() = runBlocking {
        // Z1-A minor: their "wrong, another file" is not his correction, whatever the chat is called.
        val theirs = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(
                MessageNode.of(UIMessage.user("find the report")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("here")))),
                MessageNode.of(UIMessage.user("səhv, başqa fayl")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok")))),
            ),
        )
        val bound = modes(chats = listOf(theirs), othersChat = { it == theirs.id }).events(System.currentTimeMillis())
        assertTrue(bound.toString(), bound.none { it.kind == LessonKinds.CORRECTED })
        val his = modes(chats = listOf(theirs)).events(System.currentTimeMillis())
        assertTrue("the same chat of his own counts", his.any { it.kind == LessonKinds.CORRECTED })
    }
}
