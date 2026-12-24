package me.rerere.rikkahub.service

import android.app.Application
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a chat does when the host refuses a streamed request or drops it halfway, through the app's
 * own OpenAI client. That client ends its stream by closing a channel with the failure; the scripted
 * provider of the other scenarios throws inside a plain flow, which is why they never saw it lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HostFailureScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** The model and the body of every streamed request, in order. */
    private val asked = CopyOnWriteArrayList<Pair<String, String>>()

    private val backup = Model(modelId = "backup-model", displayName = "Backup")

    /** The arguments of every run of the test's one tool. */
    private val runs = CopyOnWriteArrayList<String>()

    private val note = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { input ->
            runs += input.toString()
            listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
        },
    )

    /** A rig whose host answers a streamed request with [answer] (model, how many it had before). */
    private fun rig(withBackup: Boolean, autoRetry: Boolean = true, answer: (Request, String, Int) -> Response): ChatEngineRig {
        val host = Interceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val json = Json.parseToJsonElement(body).jsonObject
            val model = json.getValue("model").jsonPrimitive.content
            if (json["stream"]?.jsonPrimitive?.booleanOrNull != true) {
                // A title or another side call.
                chain.request().answered(200, """{"id":"s","choices":[{"message":{"role":"assistant","content":"side"},"finish_reason":"stop"}]}""")
            } else {
                asked += model to body
                answer(chain.request(), model, asked.count { it.first == model } - 1)
            }
        }
        return ChatEngineRig(listOf(note), host = host) { it.withHost(withBackup, autoRetry) }.also { rig = it }
    }

    private fun Settings.withHost(withBackup: Boolean, autoRetry: Boolean): Settings = copy(
        networkSetting = networkSetting.copy(enableAutoRetry = autoRetry),
        providers = providers.map {
            (it as ProviderSetting.OpenAI).copy(baseUrl = "https://host.invalid/v1", apiKey = "k", models = it.models + backup)
        },
        assistants = assistants.map { if (withBackup) it.copy(fallbackModelIds = listOf(backup.id)) else it },
    )

    private fun Request.answered(code: Int, body: String, type: String = "application/json"): Response =
        answered(code, body.toResponseBody(type.toMediaType()))

    private fun Request.answered(code: Int, body: ResponseBody): Response = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(code).message("status $code").body(body).build()

    private fun event(delta: String, finish: String? = null) =
        """data: {"id":"r","choices":[{"index":0,"delta":$delta${finish?.let { ",\"finish_reason\":\"$it\"" }.orEmpty()}}]}""" + "\n\n"

    private fun words(vararg words: String) = words.joinToString("") { event("""{"content":"$it"}""") }

    /** A call of [note] with [arguments] as they stand on the wire (escaped, maybe cut). */
    private fun call(id: String, arguments: String) =
        event("""{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"get_time_info","arguments":"$arguments"}}]}""")

    private fun Request.whole(vararg words: String): Response = answered(
        200,
        words(*words) + event("{}", "stop") + "data: [DONE]\n\n",
        "text/event-stream",
    )

    /** The events, then the connection breaks ([failure]) or closes with no more word (null). */
    private fun Request.cut(failure: IOException?, events: String): Response = answered(
        200,
        object : ResponseBody() {
            private val sent = Buffer().writeUtf8(events)
            private val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!sent.exhausted()) return sent.read(sink, byteCount)
                    failure?.let { throw it }
                    return -1
                }
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            override fun contentType(): MediaType = "text/event-stream".toMediaType()
            override fun contentLength(): Long = -1
            override fun source(): BufferedSource = source
        },
    )

    private fun ChatEngineRig.cards(id: kotlin.uuid.Uuid) = service.errors.value.filter { it.conversationId == id }

    @Test
    fun `a host that is down hands the turn to the backup model`() {
        // No waiting between tries: what is tested is where the failure goes, not the pauses.
        val rig = rig(withBackup = true, autoRetry = false) { request, model, _ ->
            if (model == MODEL_ID) request.answered(503, """{"error":{"message":"overloaded"}}""") else request.whole("from the ", "backup")
        }
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(listOf(MODEL_ID, backup.modelId), asked.map { it.first })
        assertEquals("from the backup", rig.persisted(id)!!.currentMessages.last().toText())
    }

    @Test
    fun `a reply cut halfway is picked up where it stopped`() {
        for (failure in listOf(IOException("connection reset"), null)) {
            asked.clear()
            val rig = rig(withBackup = false) { request, _, before ->
                if (before == 0) request.cut(failure, words("ten eleven ", "twel")) else request.whole("ve ", "thirteen")
            }
            val id = rig.newChat()

            rig.send(id, "count")
            rig.awaitIdle(id, timeoutMs = 20_000)

            assertEquals("$failure", "ten eleven twelve thirteen", rig.persisted(id)!!.currentMessages.last().toText())
            assertEquals("$failure", 2, asked.size)
            assertTrue("$failure", "ten eleven twel" in asked[1].second)
            rig.close()
        }
    }

    @Test
    fun `a finished reply stands when the connection breaks after it`() {
        val rig = rig(withBackup = true) { request, _, _ ->
            request.cut(IOException("connection reset"), words("ten ", "eleven") + event("{}", "stop"))
        }
        val id = rig.newChat()

        rig.send(id, "count")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(1, asked.size)
        assertEquals("ten eleven", rig.persisted(id)!!.currentMessages.last().toText())
        assertEquals(emptyList<Any>(), rig.cards(id))
    }

    @Test
    fun `a finished call runs when the connection breaks after it`() {
        val rig = rig(withBackup = false) { request, _, before ->
            if (before == 0) request.cut(IOException("connection reset"), call("c1", "{}") + event("{}", "tool_calls"))
            else request.whole("It is noon")
        }
        val id = rig.newChat()

        rig.send(id, "what time is it?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(1, runs.size)
        assertEquals(2, asked.size)
        assertEquals("It is noon", rig.persisted(id)!!.currentMessages.last().toText().trim())
    }

    @Test
    fun `a call cut halfway is never run, and the task goes on`() {
        for (failure in listOf(IOException("connection reset"), null)) {
            asked.clear()
            runs.clear()
            val rig = rig(withBackup = false) { request, _, before ->
                when (before) {
                    0 -> request.answered(200, call("c1", "{}") + event("{}", "tool_calls") + "data: [DONE]\n\n", "text/event-stream")
                    1 -> request.cut(failure, words("Once more. ") + call("c2", "{\\\"zone\\\":\\\"Ba"))
                    2 -> request.answered(200, call("c3", "{\\\"zone\\\":\\\"Baku\\\"}") + event("{}", "tool_calls") + "data: [DONE]\n\n", "text/event-stream")
                    else -> request.whole("It is noon")
                }
            }
            val id = rig.newChat()

            rig.send(id, "what time is it?")
            rig.awaitIdle(id, timeoutMs = 20_000)

            val reply = rig.persisted(id)!!.currentMessages.last()
            assertEquals("$failure: the cut call did not run", listOf("{}", """{"zone":"Baku"}"""), runs)
            assertEquals("$failure", 4, asked.size)
            assertTrue("$failure: ${reply.toText()}", reply.toText().endsWith("It is noon"))
            assertTrue("$failure: the model is told it never ran", "it never ran" in asked[2].second)
            assertEquals("$failure", emptyList<Any>(), rig.cards(id))
            rig.close()
        }
    }

    @Test
    fun `a host that cuts the call every time is asked three times, then he is told`() {
        val rig = rig(withBackup = false) { request, _, before ->
            request.cut(IOException("connection reset"), call("c$before", "{\\\"zone\\\":\\\"Ba"))
        }
        val id = rig.newChat()

        rig.send(id, "what time is it?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(3, asked.size)
        assertEquals(emptyList<String>(), runs)
        assertEquals(1, rig.cards(id).size)
    }

    @Test
    fun `a refused key is said, not taken for a lost connection`() {
        val rig = rig(withBackup = false) { request, _, _ ->
            request.answered(401, """{"error":{"message":"Incorrect API key provided"}}""")
        }
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitValue { rig.cards(id).firstOrNull() }
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(1, asked.size)
        val said = generateSequence(rig.cards(id).single().error) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue(said, "Incorrect API key provided" in said)
    }
}
