package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import kotlin.uuid.Uuid
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.AppForeground
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.dropMidway
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import me.rerere.rikkahub.testsupport.chat.TurnTranscript
import me.rerere.rikkahub.testsupport.chat.TurnTranscripts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Twelve scripted chats, each compared with a recorded transcript of everything a turn does: what
 * every request carried (model, thinking, tools, headers, each message with its parts) and what was
 * on disk as it went out, what ran after the turn, the chat as saved (usage, steps, stop reasons,
 * annotations, versions) and whether it moved up in the list, the error cards, the notices, the
 * status line and the queue. A change to the code behind a turn that is meant to change nothing must
 * leave all twelve files alone. A change that is meant to show in one of them is recorded again on
 * purpose (TurnTranscripts), and its diff is what the owner gets.
 *
 * Left out, because it differs from run to run or belongs elsewhere:
 * - every time and duration (when a message was written, how long a room worked). Where a time also
 *   says that something happened (a call started, a reply finished) it stays as "<time>", and the
 *   chat's own last change is "movedUp": later than at the stage before;
 * - ids: counters by first appearance. Two places with the same id still have the same counter;
 * - today's date, the minutes a turn has left (one budget for the whole turn: TurnEndingScenarioTest
 *   and TurnArgumentsScenarioTest), and a compaction card's token estimate (the estimator learns
 *   from every request of the process);
 * - fields that are null, false, zero or empty (one that gets a value shows as new);
 * - what passes by while a reply streams: how many chunks reach the screen, the saves in between and
 *   the live progress notice depend on the machine's speed. TurnWriteBackScenarioTest,
 *   StopKeepsCostScenarioTest and TurnNoticeScenarioTest hold those. The status line is written
 *   down where it stands still: as each request goes out, and after the turn;
 * - a tool's description and schema (names only): they are built outside the turn;
 * - of a post-turn extraction prompt, its rules (they name the clock): its first line and what it
 *   reads stay.
 *
 * The models, the assistants and the messages are made new for every play, and the models have
 * names no other test uses: what the process remembers about a model or an assistant from earlier
 * tests (token estimates, learned style) cannot reach a transcript.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnTranscriptTest {

    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val foreground = AppForeground()

    @Before
    fun setUp() {
        foreground.set(inFront = false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        foreground.restore()
    }

    /** Who plays: Aster on model one (its backup is model two), Birch on model two. */
    private class Cast {
        val one = Model(modelId = ONE, displayName = "Model One", abilities = listOf(ModelAbility.TOOL))
        val two = Model(modelId = TWO, displayName = "Model Two", abilities = listOf(ModelAbility.TOOL))
        val fast = Model(modelId = FAST, displayName = "Model Fast")
        val summaries = Model(modelId = SUMMARIES, displayName = "Model Summaries")
        val aster = Assistant(
            name = "Aster",
            systemPrompt = "You are Aster. Answer in one line.",
            customHeaders = listOf(CustomHeader("X-Aster", "1")),
        )
        val birch = Assistant(
            name = "Birch",
            systemPrompt = "You are Birch. You like numbers.",
            chatModelId = two.id,
            customHeaders = listOf(CustomHeader("X-Birch", "1")),
        )

        /** Aster with model two to fall back on. */
        fun withBackup(s: Settings): Settings =
            s.copy(assistants = s.assistants.map { if (it.id == aster.id) it.copy(fallbackModelIds = listOf(two.id)) else it })
    }

    /** One chat being played. */
    private class Play(val rig: ChatEngineRig, val cast: Cast, val id: Uuid, private val transcript: TurnTranscript) {
        fun script(model: String, vararg steps: GatedScriptedProvider.Step) = rig.provider.script(model, *steps)

        fun send(text: String) = rig.send(id, text)

        fun stage(name: String, finished: Boolean = true, until: (Conversation) -> Boolean = { true }) =
            transcript.stage(name, finished, until)
    }

    private fun played(
        name: String,
        tools: () -> List<Tool> = { emptyList() },
        settings: Cast.(Settings) -> Settings = { it },
        history: List<Pair<String, String>> = emptyList(),
        play: Play.() -> Unit,
    ) = TurnTranscripts.check(name) {
        val cast = Cast()
        // The shade is one for the whole test, and each play starts with an empty one.
        RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java).cancelAll()
        val rig = ChatEngineRig(tools(), loopDispatcher = TurnTranscripts.loopDispatcher) { s ->
            cast.settings(
                s.copy(
                    providers = s.providers.map { p ->
                        (p as ProviderSetting.OpenAI).copy(models = listOf(cast.one, cast.two, cast.fast, cast.summaries))
                    },
                    chatModelId = cast.one.id,
                    fastModelId = cast.fast.id,
                    compressModelId = cast.summaries.id,
                    assistants = listOf(cast.aster, cast.birch),
                    assistantId = cast.aster.id,
                    // The app's own two prompts name the phone's language (afterTheTurn knows this title prompt).
                    titlePrompt = "Title for:\n{content}",
                    compressPrompt = "Sum this up in {target_tokens} tokens:\n{content}",
                    displaySetting = s.displaySetting.copy(userNickname = "Sam", enableNotificationOnMessageGeneration = true),
                ),
            )
        }
        try {
            rig.companionInMemory()
            rig.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn
            val id = rig.newChat(history.flatMap { (asked, answered) -> listOf(UIMessage.user(asked), UIMessage.assistant(answered)) })
            val transcript = TurnTranscript(rig, id)
            Play(rig, cast, id, transcript).play()
            assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
            transcript.text(name)
        } finally {
            ToolRuntimeLimits.maxToolSteps = stepsBefore
            // Its coroutines stop with it, so nothing of this play runs into the next one.
            rig.endProcess().close()
        }
    }

    private fun usage(prompt: Int, out: Int) = TokenUsage(promptTokens = prompt, completionTokens = out, totalTokens = prompt + out)

    /** A read-only tool the approval policy runs unasked. */
    private fun read(name: String, answer: String, together: Boolean = false, before: suspend () -> Unit = {}) = Tool(
        name = name,
        description = "reads one thing",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        parallelSafe = together,
        execute = {
            before()
            listOf(UIMessagePart.Text(answer))
        },
    )

    private fun time() = read("get_time_info", """{"time":"12:00"}""")

    /** A tool that asks first (not in the policy tables). */
    private fun note() = Tool(
        name = "send_note",
        description = "sends a note",
        needsApproval = { true },
        execute = { listOf(UIMessagePart.Text("sent")) },
    )

    private fun call(id: String, name: String, input: String = "{}") = UIMessagePart.Tool(toolCallId = id, toolName = name, input = input)

    private fun Conversation.endsWith(text: String): Boolean = currentMessages.lastOrNull()?.toText()?.endsWith(text) == true

    @Test
    fun `a plain reply with its thinking, then a second question`() = played("plain-reply") {
        script(
            ONE,
            GatedScriptedProvider.Step.Reply(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning(reasoning = "Redwoods grow tallest.", finishedAt = null),
                        UIMessagePart.Text("A coast redwood, 116 metres tall."),
                    ),
                    usage = usage(120, 14),
                ),
            ),
            reply("In northern California.", usage = usage(160, 6)),
        )
        send("What is the tallest tree?")
        stage("answered")
        send("Where does it grow?")
        stage("the second question answered")
    }

    @Test
    fun `three tools one after the other, planned first and checked after`() = played(
        "three-tools",
        tools = { listOf(time(), read("get_battery_status", """{"level":80}"""), read("get_volume", """{"volume":3}""")) },
    ) {
        script(FAST, reply("1. Read the time\n2. Read the battery\n3. Read the volume"))
        script(
            ONE,
            toolCall("call-1", "get_time_info", "{}", usage = usage(200, 10)),
            toolCall("call-2", "get_battery_status", "{}", usage = usage(230, 11)),
            toolCall("call-3", "get_volume", "{}", usage = usage(260, 12)),
            reply("Noon, 80 percent, volume 3.", usage = usage(290, 13)),
        )
        send("Please check the time, the battery and the volume, and then tell me all three in one line.")
        stage("answered")
    }

    @Test
    fun `three tools at once, the second one fails`() = played(
        "parallel-tools",
        tools = {
            listOf(
                // The first is the slowest: results land in the order the calls were made.
                read("get_time_info", """{"time":"12:00"}""", together = true) { delay(60) },
                read("get_battery_status", "", together = true) { error("the battery did not answer") },
                read("get_volume", """{"volume":3}""", together = true),
            )
        },
    ) {
        script(
            ONE,
            GatedScriptedProvider.Step.Reply(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Text("Let me look."),
                        call("call-1", "get_time_info"),
                        call("call-2", "get_battery_status"),
                        call("call-3", "get_volume"),
                    ),
                    usage = usage(200, 30),
                ),
            ),
            reply("Noon, volume 3; the battery did not answer.", usage = usage(260, 12)),
        )
        send("Time, battery, volume?")
        stage("answered")
    }

    @Test
    fun `a call that waits for his approval, then goes on`() = played("approval-then-resume", tools = { listOf(note()) }) {
        script(
            ONE,
            toolCall("call-1", "send_note", """{"to":"Dana","text":"Lunch at one"}""", usage = usage(150, 20)),
            reply("Sent.", usage = usage(190, 3)),
        )
        send("Ask Dana to lunch")
        stage("waiting for him", finished = false) { chat -> chat.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        stage("approved") { it.endsWith("Sent.") }
    }

    @Test
    fun `Stop in the middle of a text`() = played("stop-mid-text") {
        script(ONE, reply("A coast redwood, 116 metres.", pauseAfterChunk = 1, usage = usage(120, 14)))
        send("What is the tallest tree?")
        rig.awaitGate(rig.provider.gate(ONE, 1), timeoutMs = 20_000)
        rig.awaitState(id, timeoutMs = 20_000) { it.endsWith("A coast redwoo") }
        rig.drive { rig.service.stopGeneration(id) }
        stage("stopped", finished = false)
    }

    @Test
    fun `Stop in the middle of a tool`() = played(
        "stop-mid-tool",
        tools = { listOf(time(), read("get_volume", "never") { awaitCancellation() }) },
    ) {
        script(
            ONE,
            toolCall("call-1", "get_time_info", "{}", usage = usage(200, 10)),
            toolCall("call-2", "get_volume", "{}", usage = usage(230, 11)),
        )
        send("Time and volume?")
        rig.awaitState(id, timeoutMs = 20_000) { chat ->
            chat.currentMessages.lastOrNull()?.getTools()?.any { it.toolCallId == "call-2" && it.executionStartedAt != null } == true
        }
        rig.drive { rig.service.stopGeneration(id) }
        stage("stopped", finished = false)
    }

    @Test
    fun `a model that goes down after a tool, and the backup that finishes`() = played(
        "failover",
        tools = { listOf(time()) },
        settings = { withBackup(it) },
    ) {
        script(ONE, toolCall("call-1", "get_time_info", "{}", usage = usage(200, 10)), GatedScriptedProvider.Step.Fail(DOWN))
        script(TWO, reply("It is noon.", usage = usage(240, 5)))
        send("What time is it?")
        stage("answered by the backup")
    }

    @Test
    fun `a request that is too long is summed up and sent again`() = played(
        "too-long-retry",
        history = listOf("Where shall we go?" to "To the lake.", "What do we bring?" to "Bread and cheese."),
    ) {
        script(ONE, GatedScriptedProvider.Step.Fail(TOO_LONG), reply("Take a coat, it is windy.", usage = usage(90, 8)))
        script(SUMMARIES, reply("Sam plans a trip to the lake with bread and cheese."))
        send("And the weather?")
        stage("answered from the summary")
    }

    @Test
    fun `a turn out of steps that reflects and tries once more`() = played(
        "reflection-retry",
        tools = { listOf(time()) },
    ) {
        ToolRuntimeLimits.maxToolSteps = 1
        script(
            FAST,
            reply("1. Read the time at both offices"),
            reply("GUIDANCE: read the south office too, then answer."),
            reply("1. Read the south office\n2. Answer"),
        )
        script(
            ONE,
            toolCall("call-1", "get_time_info", """{"office":"north"}""", usage = usage(200, 10)),
            toolCall("call-2", "get_time_info", """{"office":"south"}""", usage = usage(240, 11)),
            reply("Noon in both, so both are open.", usage = usage(280, 9)),
        )
        send("Find out what time it is at the north and at the south office and tell me which is open.")
        stage("answered on the second try")
    }

    @Test
    fun `a dropped connection, picked up where it stopped`() = played("drop-and-resume") {
        script(ONE, dropMidway("A coast redwood, 116 metres."), reply("d, 116 metres.", usage = usage(130, 6)))
        send("What is the tallest tree?")
        stage("the rest arrived")
    }

    @Test
    fun `a new version of an old answer, finished by the backup`() = played(
        "regenerate-with-fallback",
        tools = { listOf(time()) },
        settings = { withBackup(it) },
        history = listOf("Hello" to "Hello Sam.", "What time is it?" to "I cannot tell.", "Never mind" to "All right."),
    ) {
        script(ONE, toolCall("call-1", "get_time_info", "{}", usage = usage(200, 10)), GatedScriptedProvider.Step.Fail(DOWN))
        script(TWO, reply("It is noon.", usage = usage(240, 5)))
        val old = rig.service.getConversationFlow(id).value.currentMessages.single { it.toText() == "I cannot tell." }
        rig.service.regenerateAtMessage(id, old)
        stage("the new version stands") { it.endsWith("It is noon.") }
    }

    @Test
    fun `a crew of two answers in turn`() = played("crew-round") {
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    title = "Weekend",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(cast.birch.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
                )
            }
            rig.service.persistLiveState(id)
        }
        rig.provider.route("""{"to": ["Birch"], "everyone": false, "greeting": false}""")
        script(TWO, reply("Nine kilometres, two hours.", usage = usage(300, 8)))
        script(ONE, reply("Then we start at ten.", usage = usage(340, 7)))
        send("How long is the walk?")
        stage("both answered") { chat -> chat.currentMessages.any { it.toText() == "Then we start at ten." } }
    }

    @Test
    fun `a difference is shown at the first place it is seen`() {
        val recorded = """{"stages":[{"requests":[{"model":"a"},{"model":"b"}],"cards":["x"]}]}"""
        assertNull(TurnTranscripts.difference(recorded, recorded))
        assertEquals(
            "/stages[1]/requests[2]/model\n  was: \"b\"\n  now: \"c\"",
            TurnTranscripts.difference(recorded, """{"stages":[{"requests":[{"model":"a"},{"model":"c"}]}]}"""),
        )
        assertEquals(
            "/stages[1]/requests[2] is gone, it was:\n  {\"model\":\"b\"}",
            TurnTranscripts.difference(recorded, """{"stages":[{"requests":[{"model":"a"}],"cards":["x"]}]}"""),
        )
        assertEquals(
            "/stages[1]/notices is new:\n  [\"done\"]",
            TurnTranscripts.difference(recorded, """{"stages":[{"requests":[{"model":"a"},{"model":"b"}],"cards":["x"],"notices":["done"]}]}"""),
        )
    }

    private companion object {
        const val ONE = "model-one"
        const val TWO = "model-two"
        const val FAST = "model-fast"
        const val SUMMARIES = "model-summaries"

        val DOWN = ProviderRetriesExhaustedException("gave up", HttpException("unavailable", statusCode = 503))
        val TOO_LONG = IllegalStateException("This model's maximum context length is 8192 tokens")
    }
}
