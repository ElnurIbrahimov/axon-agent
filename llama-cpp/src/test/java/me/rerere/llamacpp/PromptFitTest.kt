package me.rerere.llamacpp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil

/**
 * The history used to be trimmed by an estimate of four bytes a token. Dense text (code, many
 * languages) takes far more tokens than that, so a history the estimate let through overflowed
 * the context, native code failed the read with "prompt does not fit the context", and an
 * on-device chat with nothing to compact it failed on every turn. Native code now counts the
 * rendered prompt, and the history is trimmed until the count fits.
 */
class PromptFitTest {

    /** Text one token a character: four times denser than the byte estimate assumes. */
    private class DenseNative : LlamaCppNative by NoopNative() {
        val requests = mutableListOf<JSONObject>()
        val generated = mutableListOf<JSONObject>()

        override fun modelInfo(handle: Long): String = modelInfoJson(nCtxTrain = 4096)

        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            val request = JSONObject(requestJson)
            requests += request
            return renderDense(request.getJSONArray("messages"))
        }

        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            generated += JSONObject(appliedTemplateJson)
            onPiece("ok")
            return GenerationStop.END
        }

        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    /** Records each request and counts nothing, like a native side without counts: the byte trim
     *  alone decides what is sent. */
    private class EstimateOnlyNative(private val nCtxTrain: Int) : LlamaCppNative by NoopNative() {
        val requests = mutableListOf<JSONObject>()

        override fun modelInfo(handle: Long): String = modelInfoJson(nCtxTrain)

        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            requests += JSONObject(requestJson)
            return "{}"
        }

        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    /** Fails the template the way Gemma's does unless the roles after the system prompt go user,
     *  assistant, user...; counts a token every four characters. */
    private class AlternatingNative : LlamaCppNative by NoopNative() {
        val requests = mutableListOf<JSONObject>()

        override fun modelInfo(handle: Long): String = modelInfoJson(nCtxTrain = 4096)

        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            val request = JSONObject(requestJson)
            requests += request
            val messages = request.getJSONArray("messages")
            val roles = (0 until messages.length()).map { messages.getJSONObject(it).getString("role") }
            roles.filter { it != "system" }.forEachIndexed { index, role ->
                check(role == (if (index % 2 == 0) "user" else "assistant")) {
                    "Conversation roles must alternate user/assistant/user/assistant/..."
                }
            }
            val prompt = (0 until messages.length()).joinToString("") { messages.getJSONObject(it).optString("content") }
            return JSONObject().put("prompt", prompt).put("prompt_tokens", prompt.length / 4).toString()
        }

        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    /** Six tools with descriptions as long as real ones. */
    private fun plannerTools(): List<Tool> =
        listOf("plan_beds", "check_hives", "order_seeds", "log_harvest", "read_weather", "set_reminder").map { name ->
            Tool(
                name = name,
                description = "Use $name when Ada asks about her garden. " +
                    "It explains in detail what it does and when to call it. ".repeat(6),
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put(
                                "detail",
                                buildJsonObject {
                                    put("type", "string")
                                    put("description", "What Ada wants, in her own words, as plain text.")
                                },
                            )
                        },
                    )
                },
                execute = { emptyList() },
            )
        }

    private val params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64)

    private suspend fun loaded(native: DenseNative): LlamaCppRuntime =
        LlamaCppRuntime(native).also { it.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L) }

    private fun gardenChat(pairs: Int, newest: String = "And what about the tomatoes, Mira asks?"): List<UIMessage> =
        listOf(UIMessage.system("You help Mira plan her garden.")) +
            (1..pairs).flatMap { i ->
                listOf(
                    UIMessage.user("Question $i from Mira: " + "x".repeat(140)),
                    UIMessage.assistant("Answer $i: " + "y".repeat(140)),
                )
            } +
            UIMessage.user(newest)

    private fun JSONObject.messages(): List<JSONObject> {
        val array = getJSONArray("messages")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    // through the provider -------------------------------------------------------------------

    @Test
    fun `a dense history the byte estimate lets through is trimmed until its real count fits`() = runBlocking {
        val native = DenseNative()
        val runtime = loaded(native)
        val chat = gardenChat(pairs = 12)
        assertEquals(
            "the byte estimate alone keeps every message",
            chat,
            ChatRequestMapper.trimToBudget(chat, runtime.inputBudgetBytes()),
        )
        var remembered: HistoryFit? = null

        LlamaCppProvider.streamFromLoadedModel(runtime, chat, params, onFit = { remembered = it }).toList()

        val read = native.generated.single()
        assertTrue(
            "the prompt read is within the budget: ${read.getInt("prompt_tokens")} of ${runtime.inputBudgetTokens()}",
            read.getInt("prompt_tokens") <= runtime.inputBudgetTokens(),
        )
        val sent = native.requests.last().messages()
        assertEquals("the system prompt stays", "system", sent.first().getString("role"))
        assertEquals("the history opens with the user", "user", sent[1].getString("role"))
        assertEquals("And what about the tomatoes, Mira asks?", sent.last().getString("content"))
        assertTrue("some history beyond the newest message stays", sent.size > 2)
        assertEquals("the try, the newest turn alone, then the cut", 3, native.requests.size)
        assertTrue("the chat's next turn starts from a smaller budget: $remembered", remembered!!.scale < 1.0)
        assertEquals(ChatRequestMapper.firstMessageId(chat), remembered!!.firstMessageId)
        runtime.unload()
    }

    @Test
    fun `at 8K a long system prompt is counted once, so the history beside it stays`() = runBlocking {
        val native = EstimateOnlyNative(nCtxTrain = 8192)
        val runtime = LlamaCppRuntime(native)
        // An assistant's instructions with the frozen context block that rides in the system message.
        val system = ("You are Juno, a patient planning helper for Ada. Answer briefly. ".repeat(40)).take(2_600) +
            "\n<context>\n" + ("- Ada keeps bees and grows tomatoes on the north plot. ".repeat(60)).take(3_300) + "\n</context>"
        val tools = plannerTools()
        runtime.load(
            "/tmp/m.gguf",
            ChatRequestMapper.toolDeclarations(tools),
            systemPromptBytes = system.toByteArray(Charsets.UTF_8).size,
            availableRamBytes = 12_000_000_000L,
        )
        assertEquals("every tool fits the plan", emptyList<String>(), runtime.droppedToolNames())
        val chat = listOf(UIMessage.system(system)) +
            (0 until 8).flatMap { i ->
                listOf(
                    UIMessage.user("Question $i from Ada about the hives and the beds, " + "q".repeat(250)),
                    UIMessage.assistant("Answer $i: here is what to do next with the hives, " + "a".repeat(250)),
                )
            } +
            UIMessage.user("And what should Ada plant next week?")

        LlamaCppProvider.streamFromLoadedModel(runtime, chat, params.copy(tools = tools)).toList()

        val sent = native.requests.single().messages()
        val history = sent.filter { it.getString("role") != "system" }
        assertTrue("history beyond the newest message stays: ${history.size} messages", history.size > 1)
        assertEquals("And what should Ada plant next week?", history.last().getString("content"))
        runtime.unload()
    }

    @Test
    fun `a newest message over the budget on its own still goes when the context holds it`() = runBlocking {
        val native = DenseNative()
        val runtime = loaded(native)
        // 2,000 tokens: over the 1,298 the prompt may take of a 4,096 context, but readable.
        val chat = gardenChat(pairs = 3, newest = "Mira pastes her planting log: " + "z".repeat(2000))

        LlamaCppProvider.streamFromLoadedModel(runtime, chat, params).toList()

        val sent = native.requests.last().messages()
        assertEquals("only the system prompt and the newest message are left", 2, sent.size)
        assertTrue(sent.last().getString("content").startsWith("Mira pastes her planting log"))
        assertEquals("it was read", 1, native.generated.size)
        runtime.unload()
    }

    @Test
    fun `a newest message the context cannot hold fails before anything is read, as an overflow`() = runBlocking {
        val native = DenseNative()
        val runtime = loaded(native)
        val chat = gardenChat(pairs = 3, newest = "Mira pastes her whole diary: " + "z".repeat(5000))

        val error = runCatching { LlamaCppProvider.streamFromLoadedModel(runtime, chat, params).toList() }
            .exceptionOrNull()

        assertTrue("expected the overflow error, got $error", error?.message?.contains("prompt does not fit the context") == true)
        assertTrue("nothing was read", native.generated.isEmpty())
        runtime.unload()
    }

    @Test
    fun `a tool call keeps its result and the trimmed history still opens with the user`() = runBlocking {
        val native = DenseNative()
        val runtime = loaded(native)
        val toolTurns = (1..8).flatMap { i ->
            listOf(
                UIMessage.user("Will it rain on day $i, Tomas? " + "x".repeat(120)),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Text("Let me check day $i."),
                        UIMessagePart.Tool(
                            toolCallId = "call-$i",
                            toolName = "get_weather",
                            input = """{"day":$i}""",
                            output = listOf(UIMessagePart.Text("Day $i: light rain " + "r".repeat(100))),
                        ),
                    ),
                ),
                UIMessage.assistant("So day $i looks wet. " + "y".repeat(80)),
            )
        }
        val chat = listOf(UIMessage.system("You forecast for Tomas.")) + toolTurns + UIMessage.user("And next week?")

        LlamaCppProvider.streamFromLoadedModel(runtime, chat, params).toList()

        val sent = native.requests.last().messages()
        assertTrue("trimmed", sent.size < ChatRequestMapper.toRequestJson(chat, emptyList()).let { JSONObject(it).getJSONArray("messages").length() })
        assertEquals("user", sent[1].getString("role"))
        val calledIds = mutableSetOf<String>()
        sent.forEach { message ->
            message.optJSONArray("tool_calls")?.let { calls ->
                (0 until calls.length()).forEach { calledIds += calls.getJSONObject(it).getString("id") }
            }
            if (message.getString("role") == "tool") {
                assertTrue("a result without its call: $message", message.getString("tool_call_id") in calledIds)
            }
        }
        assertTrue(native.generated.single().getInt("prompt_tokens") <= runtime.inputBudgetTokens())
        runtime.unload()
    }

    @Test
    fun `a long newest message keeps its whole turn, so a template that wants the user first still takes it`() = runBlocking {
        val native = AlternatingNative()
        val runtime = LlamaCppRuntime(native).also { it.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L) }
        // Bo's notes and the reply being written exceed the byte budget together.
        val chat = listOf(
            UIMessage.system("You help Bo with his notes."),
            UIMessage.user("Bo asks about the shed " + "q".repeat(40)),
            UIMessage.assistant("Here is the plan " + "a".repeat(40)),
            UIMessage.user("Bo pastes his notes: " + "n".repeat(5000)),
            UIMessage.assistant("Reading them now. " + "r".repeat(300)),
        )

        LlamaCppProvider.streamFromLoadedModel(runtime, chat, params).toList()

        // Trimmed message by message, the request kept the reply alone, and the template threw.
        val sent = native.requests.last().messages()
        assertEquals(listOf("system", "user", "assistant"), sent.map { it.getString("role") })
        assertTrue(sent[1].getString("content").startsWith("Bo pastes his notes"))
        runtime.unload()
    }

    // fitPrompt on its own -------------------------------------------------------------------

    private val budgetTokens = ContextPlanner.inputTokenBudget(4096)
    private val budgetBytes = ContextPlanner.inputByteBudget(4096)

    /** Templates [kept] one token a character, counting each template. */
    private class DenseTemplates {
        var count = 0
        val template: (List<UIMessage>) -> String = { kept ->
            count++
            renderDense(JSONObject(ChatRequestMapper.toRequestJson(kept, emptyList())).getJSONArray("messages"))
        }
    }

    private fun questions(n: Int) = (1..n).map { UIMessage.user(("Mira asks question number $it " + "x".repeat(80)).take(80)) }

    /** The applied blob for [kept] with [tokens] counted, and how many messages it carried. */
    private fun counted(kept: List<UIMessage>, tokens: Int): String =
        JSONObject().put("prompt_tokens", tokens).put("messages", kept.size).toString()

    /** Where [kept] starts in [chat]. */
    private fun startIn(chat: List<UIMessage>, kept: List<UIMessage>): Int = chat.indexOf(kept.first())

    @Test
    fun `turn after turn the fit carries over, the cut only moves forward and in steps`() {
        // The same messages turn after turn, as a conversation has them.
        val conversation = questions(80)
        var fit: HistoryFit? = null
        val starts = mutableListOf<Int>()
        var templates = 0
        for (turns in 40..80) {
            val chat = conversation.take(turns)
            val templating = DenseTemplates()
            val applied = LlamaCppProvider.fitPrompt(
                chat, budgetBytes, budgetTokens, contextTokens = 4096,
                lastFit = fit, onFit = { fit = it }, template = templating.template,
            )
            assertTrue("fits at $turns turns", JSONObject(applied).getInt("prompt_tokens") <= budgetTokens)
            templates += templating.count
            val sent = JSONObject(applied).getString("prompt")
            starts += chat.indexOfFirst { sent.startsWith(it.toText()) }
        }
        assertTrue("never backwards: $starts", starts.zipWithNext().none { (a, b) -> b < a })
        val moves = starts.zipWithNext().count { (a, b) -> a != b }
        assertTrue("the start moved $moves times over ${starts.size} turns: $starts", moves <= starts.size / 4)
        assertTrue("$templates templates for ${starts.size} turns", templates <= starts.size * 3 / 2)
    }

    @Test
    fun `without a count from native code the byte estimate alone decides`() {
        val chat = questions(200)
        var templates = 0
        var told = false
        val applied = LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, onFit = { told = true },
        ) { templates++; "{}" }

        assertEquals("{}", applied)
        assertEquals(1, templates)
        assertFalse("nothing learnt", told)
    }

    // At 16K the prompt may take 7,442 tokens. A long system prompt and tool set cost 4,800 of
    // them whatever the history, and the history reads 0.3 tokens a character.
    private val bigBudgetTokens = ContextPlanner.inputTokenBudget(16384)
    private val bigBudgetBytes = 17_768

    private fun longChat(): List<UIMessage> = (0 until 61).map { i ->
        val text = ("turn $i " + "h".repeat(400)).take(400)
        if (i % 2 == 0) UIMessage.user(text) else UIMessage.assistant(text)
    }

    private fun fixedPlusHistory(fixed: Int, kept: List<UIMessage>): Int =
        fixed + kept.filter { it.role != MessageRole.SYSTEM }.sumOf { ceil(it.toText().length * 0.3).toInt() }

    @Test
    fun `when the system prompt and tools are most of the overflow, one cut keeps the history that fits`() {
        val chat = longChat()
        val sizes = mutableListOf<Int>()
        var remembered: HistoryFit? = null

        val applied = LlamaCppProvider.fitPrompt(
            chat, bigBudgetBytes, bigBudgetTokens, contextTokens = 16384, onFit = { remembered = it },
        ) { kept ->
            sizes += kept.size
            counted(kept, fixedPlusHistory(4_800, kept))
        }

        val sent = JSONObject(applied)
        assertTrue("fits: ${sent.getInt("prompt_tokens")}", sent.getInt("prompt_tokens") <= bigBudgetTokens)
        // Scaling the whole count down shortened only the history and fell to the newest message.
        assertTrue("history beyond the newest message stays: ${sent.getInt("messages")}", sent.getInt("messages") > 2)
        assertEquals("the try, the newest turn alone, then the cut", 3, sizes.size)
        assertEquals(1, sizes[1])
        assertTrue(remembered!!.scale < 1.0)
    }

    @Test
    fun `the rounds are bounded, end at the newest turn, and the next turn starts from the last share tried`() {
        val chat = longChat()
        val sizes = mutableListOf<Int>()
        var remembered: HistoryFit? = null
        val template: (List<UIMessage>) -> String = { kept ->
            sizes += kept.size
            // Whatever older history goes with it, the count stays over the budget.
            counted(kept, if (kept.size == 1) 4_000 else 9_000)
        }

        val applied = LlamaCppProvider.fitPrompt(
            chat, bigBudgetBytes, bigBudgetTokens, contextTokens = 16384, onFit = { remembered = it }, template = template,
        )

        assertEquals(LlamaCppProvider.MAX_FIT_ROUNDS + 2, sizes.size)
        assertEquals("the newest turn alone is what goes", 1, JSONObject(applied).getInt("messages"))
        // It used to forget the share, and every later turn went through all the tries again.
        val newestId = ChatRequestMapper.firstMessageId(listOf(chat.last()))
        assertEquals(HistoryFit(0.25, ChatRequestMapper.firstMessageId(chat), newestId), remembered)

        sizes.clear()
        LlamaCppProvider.fitPrompt(
            chat, bigBudgetBytes, bigBudgetTokens, contextTokens = 16384,
            lastFit = remembered, onFit = { remembered = it }, template = template,
        )
        assertEquals("asked again, the newest turn goes at the first try", listOf(1), sizes)
    }

    @Test
    fun `a failed try from the cached start counts toward the bound`() {
        val chat = questions(50)
        val atLast = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.4375).toInt())
        val atUp = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.5).toInt())
        assertTrue("the share moves the cut past the cached start", startIn(chat, atLast) > startIn(chat, atUp))
        val cached = HistoryFit(0.4375, ChatRequestMapper.firstMessageId(chat), ChatRequestMapper.firstMessageId(atUp))
        val sizes = mutableListOf<Int>()

        val applied = LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = cached,
        ) { kept ->
            sizes += kept.size
            // Only the newest question fits.
            counted(kept, if (kept.size == 1) 100 else 2_000)
        }

        // The cached start, the share, the newest turn alone and one cut: a second cut made five.
        assertEquals("$sizes", LlamaCppProvider.MAX_FIT_ROUNDS + 2, sizes.size)
        assertEquals(atUp.size, sizes.first())
        assertEquals(1, JSONObject(applied).getInt("messages"))
    }

    @Test
    fun `when no older turn fits beside the newest one, it goes alone at once`() {
        val chat = longChat()
        val sizes = mutableListOf<Int>()

        val applied = LlamaCppProvider.fitPrompt(chat, bigBudgetBytes, bigBudgetTokens, contextTokens = 16384) { kept ->
            sizes += kept.size
            counted(kept, fixedPlusHistory(7_300, kept))
        }

        assertEquals("the try and the newest turn alone", listOf(sizes.first(), 1), sizes)
        assertEquals(1, JSONObject(applied).getInt("messages"))
    }

    // carried over ---------------------------------------------------------------------------

    /** English-like text: a token every four characters. */
    private fun light(kept: List<UIMessage>): String =
        counted(kept, kept.sumOf { it.toText().length } / 4)

    @Test
    fun `a fit learnt for another start of the conversation is dropped`() {
        val chat = questions(60)
        var remembered: HistoryFit? = HistoryFit(0.25, "a conversation since compacted", null)
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals("the plain byte budget again", ChatRequestMapper.trimToBudget(chat, budgetBytes), sent)
        assertNull(remembered)
    }

    @Test
    fun `the window grows back a step for free when the request stays the same`() {
        val chat = questions(5)
        val start = ChatRequestMapper.firstMessageId(chat)
        var remembered: HistoryFit? = HistoryFit(0.5, start, start)
        var templates = 0

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> templates++; light(kept) }

        assertEquals(1, templates)
        assertEquals(HistoryFit(0.5625, start, start), remembered)
    }

    @Test
    fun `the window grows back where the cut would move anyway, keeping the cached start`() {
        val chat = questions(50)
        val atLast = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.4375).toInt())
        val atUp = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.5).toInt())
        assertTrue("this turn's cut moves on at the old size", startIn(chat, atLast) > startIn(chat, atUp))
        // The cached prompt starts where the bigger window starts now.
        var remembered: HistoryFit? = HistoryFit(0.4375, ChatRequestMapper.firstMessageId(chat), ChatRequestMapper.firstMessageId(atUp))
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals("the cut stays where the cache starts", atUp, sent)
        assertEquals(0.5, remembered!!.scale, 1e-9)
    }

    @Test
    fun `the window never grows back over turns older than the cached start`() {
        val chat = questions(40)
        val atLast = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.375).toInt())
        val atUp = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.4375).toInt())
        assertTrue("the bigger window reaches back further", startIn(chat, atUp) < startIn(chat, atLast))
        var remembered: HistoryFit? = HistoryFit(0.375, ChatRequestMapper.firstMessageId(chat), ChatRequestMapper.firstMessageId(atLast))
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals(atLast, sent)
        assertEquals(0.375, remembered!!.scale, 1e-9)
    }

    @Test
    fun `where the share would move the cut on, the cached start stays while the window from it fits`() {
        val chat = questions(50)
        val atLast = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.4375).toInt())
        val atUp = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.5).toInt())
        // The cached prompt starts between the two: a step more of the share reaches past it.
        val cachedStart = startIn(chat, atUp) + 2
        assertTrue(cachedStart < startIn(chat, atLast))
        val cutId = ChatRequestMapper.firstMessageId(listOf(chat[cachedStart]))
        var remembered: HistoryFit? = HistoryFit(0.4375, ChatRequestMapper.firstMessageId(chat), cutId)
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals(chat.drop(cachedStart), sent)
        assertEquals(HistoryFit(0.5, ChatRequestMapper.firstMessageId(chat), cutId), remembered)
    }

    @Test
    fun `the window never starts before the cached start, after an edit that shortened the history`() {
        val chat = questions(50)
        val atShare = ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.5).toInt())
        // The last request started three questions on; a long message before them has since been
        // cut down, so the same share reaches back further now.
        val cachedStart = startIn(chat, atShare) + 3
        val cutId = ChatRequestMapper.firstMessageId(listOf(chat[cachedStart]))
        var remembered: HistoryFit? = HistoryFit(0.5, ChatRequestMapper.firstMessageId(chat), cutId)
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals(chat.drop(cachedStart), sent)
        assertEquals(cutId, remembered!!.cutMessageId)
    }

    @Test
    fun `a conversation the app opens with a filler keeps its fit and its cached start`() {
        val greeting = UIMessage.assistant("Good morning, Ines. The tomatoes need water today.")
        val turns = (1..8).flatMap { i ->
            listOf(UIMessage.user("Ines asks $i " + "q".repeat(100)), UIMessage.assistant("Answer $i " + "a".repeat(100)))
        }
        // The filler before an assistant-first history is new on every request.
        val chat = listOf(UIMessage.system("You help Ines."), UIMessage.user("(continuing)").copy(isSynthetic = true), greeting) + turns
        val greetingId = ChatRequestMapper.firstMessageId(listOf(greeting))
        // The last request went out whole, the filler first.
        var remembered: HistoryFit? = HistoryFit(0.25, greetingId, greetingId)
        assertTrue("the share alone cuts", ChatRequestMapper.trimTurnsToBudget(chat, (budgetBytes * 0.25).toInt()).size < chat.size)
        var sent: List<UIMessage> = emptyList()

        LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, lastFit = remembered, onFit = { remembered = it },
        ) { kept -> sent = kept; light(kept) }

        assertEquals("the cached prompt, filler and all", chat, sent)
        assertEquals(HistoryFit(0.3125, greetingId, greetingId), remembered)
    }

    @Test
    fun `the fits kept are only the ones under full scale, the most recent few`() {
        val fits = HistoryFits(capacity = 2)
        fits.put("chat-ada", HistoryFit(0.5, "a", "a"))
        fits.put("chat-ben", HistoryFit(0.25, "b", "b"))
        fits["chat-ada"]
        fits.put("chat-cy", HistoryFit(0.75, "c", "c"))

        assertNull("the least recently used went", fits["chat-ben"])
        assertEquals(0.5, fits["chat-ada"]!!.scale, 1e-9)
        fits.put("chat-ada", HistoryFit(1.0, "a", "a"))
        assertNull("full scale is the default, not kept", fits["chat-ada"])
        fits.put("chat-cy", null)
        assertEquals(0, fits.size())
        fits.put(null, HistoryFit(0.5, "d", "d"))
        assertEquals("helpers have no session", 0, fits.size())
    }

    // whole turns ----------------------------------------------------------------------------

    @Test
    fun `a cut inside a turn moves on to the next user message`() {
        val chat = listOf(
            UIMessage.system("s"),
            UIMessage.user("first question from Ines " + "x".repeat(200)),
            UIMessage.assistant("first answer " + "y".repeat(200)),
            UIMessage.assistant("first answer, continued " + "y".repeat(200)),
            UIMessage.user("second question " + "x".repeat(100)),
            UIMessage.assistant("second answer " + "y".repeat(100)),
            UIMessage.user("third question"),
        )
        val total = JSONObject(ChatRequestMapper.toRequestJson(chat, emptyList())).getJSONArray("messages").toString().length
        // A budget at which the plain trim cuts between a question and its answer.
        val budget = (total - 1 downTo 1).first { budget ->
            ChatRequestMapper.trimToBudget(chat, budget).first { it.role != MessageRole.SYSTEM }.role == MessageRole.ASSISTANT
        }
        val plain = ChatRequestMapper.trimToBudget(chat, budget)

        val kept = ChatRequestMapper.trimTurnsToBudget(chat, budget)

        assertEquals("the system prompt stays", chat[0], kept.first())
        assertEquals(
            "the answers whose question went go too",
            plain.drop(1).dropWhile { it.role != MessageRole.USER },
            kept.drop(1),
        )
        assertEquals(MessageRole.USER, kept[1].role)
        assertEquals(chat.last(), kept.last())
    }

    @Test
    fun `a cut inside the newest turn moves back to its user message`() {
        val chat = listOf(
            UIMessage.system("s"),
            UIMessage.user("earlier question"),
            UIMessage.user("the newest question from Ines"),
            UIMessage.assistant("a long tool round " + "y".repeat(400)),
            UIMessage.assistant("its follow-up"),
        )

        val kept = ChatRequestMapper.trimTurnsToBudget(chat, budgetBytes = 1)

        assertEquals(listOf(chat[0], chat[2], chat[3], chat[4]), kept)
        assertEquals(kept, ChatRequestMapper.newestTurn(chat))
    }

    @Test
    fun `the newest turn keeps the system messages and everything from the last user message`() {
        val chat = listOf(
            UIMessage.system("s"),
            UIMessage.user("old"),
            UIMessage.assistant("old answer"),
            UIMessage.system("a reminder"),
            UIMessage.user("new"),
            UIMessage.assistant("working on it"),
        )
        assertEquals(listOf(chat[0], chat[3], chat[4], chat[5]), ChatRequestMapper.newestTurn(chat))
        assertFalse(ChatRequestMapper.newestTurn(chat).contains(chat[1]))
    }

    @Test
    fun `a trimmed history opens with the owner's words, never with a message the app put in`() {
        val chat = listOf(
            UIMessage.system("You help Noor."),
            UIMessage.user("Noor asks about the beds " + "q".repeat(120)),
            UIMessage.assistant("Checking the beds " + "a".repeat(120)),
            UIMessage.user("(Noor wrote this while you were working.) Water them first.").copy(isSynthetic = true),
            UIMessage.assistant("Watered, then checked " + "a".repeat(120)),
            UIMessage.user("Noor asks about the hives " + "q".repeat(120)),
            UIMessage.assistant("The hives are fine " + "a".repeat(120)),
            UIMessage.user("Noor asks for a seed order " + "q".repeat(120)),
            UIMessage.assistant("Ordered the seeds " + "a".repeat(120)),
            UIMessage.user("Carry on with the task. Check what is already done above.").copy(isSynthetic = true),
        )

        for (budget in ChatRequestMapper.historyBytes(chat) downTo 1) {
            val kept = ChatRequestMapper.trimTurnsToBudget(chat, budget)
            val opening = kept.first { it.role != MessageRole.SYSTEM }
            assertTrue("at $budget bytes it opens with $opening", opening.role == MessageRole.USER && !opening.isSynthetic)
            assertTrue("at $budget bytes the owner's newest message stays", chat[7] in kept)
        }
        assertEquals(listOf(chat[0]) + chat.drop(7), ChatRequestMapper.newestTurn(chat))
    }

    @Test
    fun `the newest turn alone keeps the owner's message, not just the request the app put after it`() {
        val chat = listOf(UIMessage.system("You help Noor with her garden.")) +
            (1..6).flatMap { i ->
                listOf(UIMessage.user("Noor asks $i " + "q".repeat(150)), UIMessage.assistant("Answer $i " + "a".repeat(150)))
            } +
            listOf(
                UIMessage.user("Noor pastes her seed list: " + "s".repeat(1400)),
                UIMessage.assistant("Sorted the list " + "b".repeat(100)),
                UIMessage.user("Carry on with the task. Check what is already done above.").copy(isSynthetic = true),
            )

        val applied = LlamaCppProvider.fitPrompt(
            chat, budgetBytes, budgetTokens, contextTokens = 4096, template = DenseTemplates().template,
        )

        // It used to go out as the system prompt and the request to carry on, with nothing above it.
        val prompt = JSONObject(applied).getString("prompt")
        assertTrue("the owner's message is read", prompt.contains("Noor pastes her seed list"))
        assertTrue("and what followed it", prompt.endsWith("Sorted the list " + "b".repeat(100) + "Carry on with the task. Check what is already done above."))
        assertFalse("no older turn", prompt.contains("Noor asks 6"))
    }

    companion object {
        fun modelInfoJson(nCtxTrain: Int): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":$nCtxTrain,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()

        /** The applied blob for [messages] rendered one token a character: the contents in order. */
        fun renderDense(messages: JSONArray): String {
            val prompt = (0 until messages.length()).joinToString("") { messages.getJSONObject(it).optString("content") }
            return JSONObject().put("prompt", prompt).put("prompt_tokens", prompt.length).toString()
        }
    }
}
