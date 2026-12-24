package me.rerere.rikkahub.service

import android.app.Application
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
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

    /** A rig whose host answers a streamed request with [answer] (model, how many it had before). */
    private fun rig(withBackup: Boolean, answer: (Request, String, Int) -> Response): ChatEngineRig {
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
        return ChatEngineRig(host = host) { it.withHost(withBackup) }.also { rig = it }
    }

    private fun Settings.withHost(withBackup: Boolean): Settings = copy(
        // No waiting between tries: what is tested is where the failure goes, not the pauses.
        networkSetting = networkSetting.copy(enableAutoRetry = false),
        providers = providers.map {
            (it as ProviderSetting.OpenAI).copy(baseUrl = "https://host.invalid/v1", apiKey = "k", models = it.models + backup)
        },
        assistants = assistants.map { if (withBackup) it.copy(fallbackModelIds = listOf(backup.id)) else it },
    )

    private fun Request.answered(code: Int, body: String, type: String = "application/json"): Response =
        answered(code, body.toResponseBody(type.toMediaType()))

    private fun Request.answered(code: Int, body: ResponseBody): Response = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).code(code).message("status $code").body(body).build()

    private fun words(vararg words: String) = words.joinToString("") {
        """data: {"id":"r","choices":[{"index":0,"delta":{"content":"$it"}}]}""" + "\n\n"
    }

    private fun Request.whole(vararg words: String): Response = answered(
        200,
        words(*words) + """data: {"id":"r","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n",
        "text/event-stream",
    )

    /** The words, then the connection breaks ([failure]) or closes with no word that the reply is over (null). */
    private fun Request.cut(failure: IOException?, vararg words: String): Response = answered(
        200,
        object : ResponseBody() {
            private val sent = Buffer().writeUtf8(words(*words))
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
        val rig = rig(withBackup = true) { request, model, _ ->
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
                if (before == 0) request.cut(failure, "ten eleven ", "twel") else request.whole("ve ", "thirteen")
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
