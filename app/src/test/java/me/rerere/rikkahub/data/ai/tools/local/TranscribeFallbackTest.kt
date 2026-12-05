package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transcribe.CloudTranscriber
import me.rerere.rikkahub.data.ai.transcribe.TranscribeEngine
import me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome
import me.rerere.rikkahub.data.ai.transcribe.geminiTranscribeMessages
import me.rerere.rikkahub.data.ai.transcribe.pickTranscribeEngine
import me.rerere.rikkahub.data.ai.transcribe.transcriptionRequest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * W3: transcribe_audio_file works without Termux: an OpenAI- or Groq-compatible
 * /audio/transcriptions endpoint from a provider he already has, else Gemini hearing the audio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranscribeFallbackTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun openAi(key: String = "sk-test-123", baseUrl: String = "https://api.openai.com/v1") =
        ProviderSetting.OpenAI(name = "OpenAI", apiKey = key, baseUrl = baseUrl)

    private fun groq() = ProviderSetting.OpenAI(name = "Groq", apiKey = "gsk_test", baseUrl = "https://api.groq.com/openai/v1")

    private fun google(vararg ids: String) = ProviderSetting.Google(
        name = "Gemini",
        apiKey = "AIza-test",
        models = ids.map { Model(modelId = it, displayName = it) },
    )

    private fun voiceNote(name: String = "voice.oga", bytes: Int = 64): File =
        tmp.newFile(name).apply { writeBytes(ByteArray(bytes) { 1 }) }

    /** Wave 2 (W m9): the Gemini sign-in counts only when the account repository has an account. */
    @Test
    fun geminiSignInCountsOnlyWhenSignedIn() {
        val oauth = ProviderSetting.GeminiOAuth(enabled = true, models = listOf(Model(modelId = "gemini-3-flash", type = ModelType.CHAT)))
        assertNull("enabled but signed out", pickTranscribeEngine(listOf(oauth), geminiSignedIn = false))
        assertTrue(pickTranscribeEngine(listOf(oauth), geminiSignedIn = true) is TranscribeEngine.Gemini)
    }

    @Test
    fun anEndpointHeAlreadyHasIsPicked() {
        val openai = pickTranscribeEngine(listOf(ProviderSetting.OpenAI(name = "DeepSeek", apiKey = "k", baseUrl = "https://api.deepseek.com/v1"), openAi()))
        assertTrue(openai is TranscribeEngine.Endpoint)
        openai as TranscribeEngine.Endpoint
        assertEquals("https://api.openai.com/v1/audio/transcriptions", openai.url)
        assertEquals("gpt-transcribe", openai.model)
        // The key never shows in what the engine prints.
        assertFalse(openai.toString(), openai.toString().contains("sk-test-123"))

        val g = pickTranscribeEngine(listOf(groq())) as TranscribeEngine.Endpoint
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", g.url)
        assertEquals("whisper-large-v3-turbo", g.model)

        // A provider without a key, or switched off, doesn't count.
        assertNull(pickTranscribeEngine(listOf(openAi(key = ""), groq().copy(enabled = false))))
    }

    @Test
    fun geminiHearsTheAudioWhenThereIsNoEndpoint() {
        val engine = pickTranscribeEngine(listOf(google("gemini-2.5-pro-preview-tts", "gemini-3-pro", "gemini-3-flash")))
        assertTrue(engine is TranscribeEngine.Gemini)
        assertEquals("gemini-3-flash", (engine as TranscribeEngine.Gemini).model.modelId)
        // An endpoint wins when both are there.
        assertTrue(pickTranscribeEngine(listOf(google("gemini-3-flash"), groq())) is TranscribeEngine.Endpoint)
        // A Google provider with only image or embedding models has nothing to listen with.
        assertNull(pickTranscribeEngine(listOf(google().copy(models = listOf(Model(modelId = "text-embedding-004", type = ModelType.EMBEDDING))))))

        val messages = geminiTranscribeMessages(voiceNote(), language = "az")
        val audio = messages.last().parts.filterIsInstance<UIMessagePart.Audio>().single()
        assertTrue(audio.url, audio.url.startsWith("file://") && audio.url.endsWith("voice.oga"))
        assertTrue(messages.last().toText().contains("az"))
    }

    @Test
    fun theRequestIsBuiltAsTheVendorDocumentsIt() {
        val file = voiceNote()
        val openai = transcriptionRequest(pickTranscribeEngine(listOf(openAi())) as TranscribeEngine.Endpoint, file, "ru")
        assertEquals("POST", openai.method)
        assertEquals("https://api.openai.com/v1/audio/transcriptions", openai.url.toString())
        assertEquals("Bearer sk-test-123", openai.header("Authorization"))
        val body = Buffer().also { openai.body!!.writeTo(it) }.readUtf8()
        assertTrue(body, body.contains("name=\"model\"") && body.contains("gpt-transcribe"))
        // gpt-transcribe takes languages[]; a Telegram .oga goes as .ogg, a name the endpoint knows.
        assertTrue(body, body.contains("name=\"languages[]\""))
        assertFalse(body, body.contains("name=\"language\""))
        assertTrue(body, body.contains("filename=\"voice.ogg\""))

        val groq = transcriptionRequest(pickTranscribeEngine(listOf(groq())) as TranscribeEngine.Endpoint, file, "az")
        val groqBody = Buffer().also { groq.body!!.writeTo(it) }.readUtf8()
        assertTrue(groqBody, groqBody.contains("name=\"language\"") && groqBody.contains("whisper-large-v3-turbo"))
        val noHint = transcriptionRequest(pickTranscribeEngine(listOf(groq())) as TranscribeEngine.Endpoint, file, null)
        assertFalse(Buffer().also { noHint.body!!.writeTo(it) }.readUtf8().contains("name=\"language\""))
    }

    @Test
    fun theEndpointsTextComesBack() = runBlocking {
        val sent = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            sent += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"text":"Salam, necəsən?"}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        val transcriber = CloudTranscriber(context, { listOf(groq()) }, http, ProviderManager(http, context))
        val outcome = transcriber.transcribe(voiceNote(), language = null)
        assertEquals("Salam, necəsən?", (outcome as TranscribeOutcome.Text).text)
        assertEquals(listOf("https://api.groq.com/openai/v1/audio/transcriptions"), sent)
    }

    @Test
    fun aRefusedKeyIsNamedWithoutTheKey() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body("""{"error":{"message":"Incorrect API key provided: sk-tes*****-123"}}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        val outcome = CloudTranscriber(context, { listOf(openAi()) }, http, ProviderManager(http, context)).transcribe(voiceNote(), null)
        outcome as TranscribeOutcome.Failed
        assertFalse(outcome.detail, outcome.detail.contains("sk-"))
        assertTrue(outcome.detail, outcome.detail.contains("401"))
    }

    @Test
    fun noProviderGivesAClearMessage() = runBlocking {
        val http = OkHttpClient()
        val transcriber = CloudTranscriber(context, { listOf(ProviderSetting.OpenAI(name = "DeepSeek", apiKey = "k", baseUrl = "https://api.deepseek.com/v1")) }, http, ProviderManager(http, context))
        val tool = transcribeAudioFileTool(context, termuxEnabled = false, transcriber = transcriber)
        val file = File(context.filesDir, "recordings/meeting.m4a").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(32) { 2 }) }
        val out = tool.execute(Json.parseToJsonElement("""{"path":"${file.absolutePath.replace('\\', '/')}"}"""))
        val json = Json.parseToJsonElement((out.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("no_transcription_service", json["error"]!!.jsonPrimitive.content)
        val detail = json["detail"]!!.jsonPrimitive.content
        listOf("OpenAI", "Groq", "Gemini").forEach { assertTrue(detail, detail.contains(it)) }
    }

    /**
     * Wave 2 (W m8), wave 4 (N3): whisper goes first, and any failure of it sends the file on to the
     * cloud service: its own timeout, no shared-storage access in Termux, ffmpeg, an empty
     * transcript... At bb134f6b his Telegram notes were transcribed by the cloud in each of these.
     */
    @Test
    fun anyWhisperFailureFallsBackToTheCloud() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"text":"Salam"}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        val transcriber = CloudTranscriber(context, { listOf(groq()) }, http, ProviderManager(http, context))
        val file = File(context.filesDir, "recordings/note.oga").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(32) { 2 }) }
        val input = Json.parseToJsonElement("""{"path":"${file.absolutePath.replace('\\', '/')}"}""")
        fun whisperAnswering(json: String, ran: MutableList<String>) =
            me.rerere.ai.core.Tool(name = "transcribe_audio_file", description = "whisper", execute = { ran += json; listOf(UIMessagePart.Text(json)) })
        listOf(
            "termux_storage_not_allowed", "ffmpeg_conversion_failed", "whisper_failed", "empty_transcript",
            "termux_error", "staging_failed", "too_large", "timeout", "whisper_not_installed",
        ).forEach { code ->
            val ran = mutableListOf<String>()
            val tool = transcribeAudioFileTool(context, termuxEnabled = true, transcriber = transcriber, whisper = whisperAnswering("""{"error":"$code","detail":"x"}""", ran))
            val json = Json.parseToJsonElement((tool.execute(input).single() as UIMessagePart.Text).text).jsonObject
            assertEquals(code, "Salam", json["text"]?.jsonPrimitive?.content)
            assertEquals("whisper still first", 1, ran.size)
        }
        // Whisper's own transcript still wins when it works.
        val ok = transcribeAudioFileTool(context, termuxEnabled = true, transcriber = transcriber, whisper = whisperAnswering("""{"text":"from whisper"}""", mutableListOf()))
        assertTrue(Json.parseToJsonElement((ok.execute(input).single() as UIMessagePart.Text).text).jsonObject["text"].toString().contains("from whisper"))
        // With no cloud service, whisper's own error is the answer, not "no service".
        val none = CloudTranscriber(context, { emptyList() }, http, ProviderManager(http, context))
        val alone = transcribeAudioFileTool(context, termuxEnabled = true, transcriber = none, whisper = whisperAnswering("""{"error":"termux_storage_not_allowed","detail":"x"}""", mutableListOf()))
        assertEquals("termux_storage_not_allowed", Json.parseToJsonElement((alone.execute(input).single() as UIMessagePart.Text).text).jsonObject["error"]?.jsonPrimitive?.content)
        assertTrue(whisperNotSetUp("whisper_not_installed"))
        assertFalse(whisperNotSetUp("termux_storage_not_allowed"))
    }

    /** Wave 4 (N3): whisper's run and then the cloud's request fit inside the bot's wait for a note. */
    @Test
    fun theBotWaitsLongEnoughForWhisperThenTheCloud() {
        assertTrue(
            me.rerere.rikkahub.service.TelegramBotService.VOICE_TRANSCRIBE_TIMEOUT_MS >=
                WHISPER_RUN_TIMEOUT_MS + me.rerere.rikkahub.data.ai.transcribe.ENDPOINT_TIMEOUT_MS,
        )
    }

    /** Wave 2 (W m10): the language hint reaches the cloud services too, and says so. */
    @Test
    fun theLanguageHintNamesTheCloudServices() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tool = transcribeAudioFileTool(
            app,
            termuxEnabled = false,
            transcriber = CloudTranscriber(app, { emptyList() }, OkHttpClient(), ProviderManager(OkHttpClient(), app)),
        )
        val language = (tool.parameters() as me.rerere.ai.core.InputSchema.Obj).properties["language"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertTrue(language, language.contains("cloud service"))
        assertTrue(language, language.contains("'az'"))
    }
}
