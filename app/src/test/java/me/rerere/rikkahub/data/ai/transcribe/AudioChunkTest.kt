package me.rerere.rikkahub.data.ai.transcribe

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** W4: a long recording is transcribed in pieces of at most ten minutes, each well under the size caps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioChunkTest {

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val minute = 60_000_000L
    private val groq = ProviderSetting.OpenAI(name = "Groq", apiKey = "gsk_test", baseUrl = "https://api.groq.com/openai/v1")

    @Test
    fun aLongRecordingIsCutIntoTenMinutePieces() {
        assertEquals(listOf(AudioPiece(0, 5 * minute)), chunkPlan(5 * minute, 1_000_000))
        val thirty = chunkPlan(30 * minute, 7_200_000)
        assertEquals(3, thirty.size)
        assertTrue(thirty.all { it.endUs - it.startUs <= CHUNK_MAX_US })
        assertEquals(0L, thirty.first().startUs)
        assertEquals(30 * minute, thirty.last().endUs)
        thirty.zipWithNext().forEach { (a, b) -> assertEquals(a.endUs, b.startUs) }
        // A large file is cut by size too, so each piece stays well under Gemini's 14 MB.
        assertEquals(3, chunkPlan(9 * minute, 20L * 1024 * 1024).size)
    }

    @Test
    fun chunkedTranscription() = runBlocking {
        val sent = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val piece = Regex("filename=\"part(\\d)\\.m4a\"").find(body)!!.groupValues[1]
            sent += piece
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"text":"piece $piece"}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        var cutInto: File? = null
        val splitter = AudioSplitter { _, outDir ->
            cutInto = outDir
            (1..3).map { n -> File(outDir.apply { mkdirs() }, "part$n.m4a").apply { writeBytes(ByteArray(16) { n.toByte() }) } }
        }
        val recording = File(context.cacheDir, "recordings/meeting.m4a").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(64)) }
        val transcriber = CloudTranscriber(context, { listOf(groq) }, http, ProviderManager(http, context), splitter)

        val outcome = transcriber.transcribe(recording, language = null) as TranscribeOutcome.Text
        assertEquals("piece 1\npiece 2\npiece 3", outcome.text)
        assertEquals(3, outcome.pieces)
        assertEquals(listOf("1", "2", "3"), sent)
        // The pieces are deleted; the recording stays.
        assertTrue("pieces left in $cutInto", cutInto?.exists() != true)
        assertTrue(recording.isFile)
    }

    @Test
    fun aPieceThatFailsIsNamed() = runBlocking {
        var calls = 0
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            calls++
            val code = if (calls == 2) 500 else 200
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body("""{"text":"ok","error":{"message":"server busy"}}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        val splitter = AudioSplitter { _, outDir -> (1..3).map { n -> File(outDir.apply { mkdirs() }, "part$n.m4a").apply { writeBytes(ByteArray(8)) } } }
        val recording = File(context.cacheDir, "recordings/long.m4a").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(64)) }
        val outcome = CloudTranscriber(context, { listOf(groq) }, http, ProviderManager(http, context), splitter)
            .transcribe(recording, null) as TranscribeOutcome.Failed
        assertTrue(outcome.detail, outcome.detail.startsWith("Piece 2 of 3"))
        assertEquals("it stops at the failed piece", 2, calls)
    }
}
