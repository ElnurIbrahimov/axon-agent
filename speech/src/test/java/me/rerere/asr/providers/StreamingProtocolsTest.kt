package me.rerere.asr.providers

import me.rerere.asr.ASRProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingProtocolsTest {

    @Test
    fun `deepgram asks for live 16 kHz PCM with the Token scheme`() {
        val request = DeepgramStreaming(ASRProviderSetting.Deepgram(apiKey = " k ", language = "multi")).request()
        assertEquals("api.deepgram.com", request.url.host)
        assertEquals("/v1/listen", request.url.encodedPath)
        assertEquals("nova-3", request.url.queryParameter("model"))
        assertEquals("linear16", request.url.queryParameter("encoding"))
        assertEquals("16000", request.url.queryParameter("sample_rate"))
        assertEquals("true", request.url.queryParameter("interim_results"))
        assertEquals("multi", request.url.queryParameter("language"))
        assertEquals("Token k", request.header("Authorization"))
    }

    @Test
    fun `deepgram interim results are partial and speech_final ends the turn`() {
        val protocol = DeepgramStreaming(ASRProviderSetting.Deepgram(apiKey = "k"))
        fun results(text: String, isFinal: Boolean, speechFinal: Boolean) =
            """{"type":"Results","is_final":$isFinal,"speech_final":$speechFinal,"channel":{"alternatives":[{"transcript":"$text","confidence":0.9}]}}"""
        assertEquals(listOf(StreamEvent.Partial("hello wor")), protocol.read(results("hello wor", false, false)))
        assertEquals(listOf(StreamEvent.Final("hello world", endOfTurn = true)), protocol.read(results("hello world", true, true)))
        assertEquals(emptyList<StreamEvent>(), protocol.read("""{"type":"Metadata"}"""))
        assertEquals(emptyList<StreamEvent>(), protocol.read("not json"))
    }

    @Test
    fun `elevenlabs sends base64 chunks and a committing finish`() {
        val protocol = ElevenLabsScribeStreaming(ASRProviderSetting.ElevenLabsScribe(apiKey = "k"))
        val request = protocol.request()
        assertEquals("scribe_v2_realtime", request.url.queryParameter("model_id"))
        assertEquals("pcm_16000", request.url.queryParameter("audio_format"))
        assertEquals("vad", request.url.queryParameter("commit_strategy"))
        assertEquals("k", request.header("xi-api-key"))
        val chunk = protocol.audioText(byteArrayOf(1, 2, 3, 9), 3)
        assertTrue(chunk, chunk.contains(""""audio_base_64":"AQID""""))
        assertTrue(chunk, chunk.contains(""""commit":false"""))
        assertTrue(protocol.finishMessage().contains(""""commit":true"""))
        assertEquals(
            listOf(StreamEvent.Final("hi there", endOfTurn = true), StreamEvent.Finished),
            protocol.read("""{"message_type":"committed_transcript","text":"hi there"}"""),
        )
    }

    @Test
    fun `elevenlabs partials and errors`() {
        val protocol = ElevenLabsScribeStreaming(ASRProviderSetting.ElevenLabsScribe(apiKey = "k"))
        assertEquals(listOf(StreamEvent.Partial("hi")), protocol.read("""{"message_type":"partial_transcript","text":"hi"}"""))
        assertEquals(
            listOf(StreamEvent.Final("hi", endOfTurn = true)),
            protocol.read("""{"message_type":"committed_transcript","text":"hi"}"""),
        )
        assertEquals(
            listOf(StreamEvent.Error("Invalid API key")),
            protocol.read("""{"message_type":"auth_error","error":"Invalid API key"}"""),
        )
    }

    @Test
    fun `assemblyai takes the bare key and settles formatted turns`() {
        val protocol = AssemblyAIStreaming(ASRProviderSetting.AssemblyAI(apiKey = "k"))
        val request = protocol.request()
        assertEquals("streaming.assemblyai.com", request.url.host)
        assertEquals("pcm_s16le", request.url.queryParameter("encoding"))
        assertEquals("universal-3-6-pro", request.url.queryParameter("speech_model"))
        assertEquals("k", request.header("Authorization"))

        fun turn(order: Int, text: String, end: Boolean, formatted: Boolean) =
            """{"type":"Turn","turn_order":$order,"turn_is_formatted":$formatted,"end_of_turn":$end,"transcript":"$text"}"""
        assertEquals(listOf(StreamEvent.Partial("hello")), protocol.read(turn(0, "hello", false, false)))
        assertEquals(listOf(StreamEvent.Partial("hello world")), protocol.read(turn(0, "hello world", true, false)))
        assertEquals(listOf(StreamEvent.Final("Hello world.", endOfTurn = true)), protocol.read(turn(0, "Hello world.", true, true)))
    }

    @Test
    fun `assemblyai settles an unformatted ending when the next turn or termination comes`() {
        val protocol = AssemblyAIStreaming(ASRProviderSetting.AssemblyAI(apiKey = "k"))
        fun turn(order: Int, text: String, end: Boolean) =
            """{"type":"Turn","turn_order":$order,"turn_is_formatted":false,"end_of_turn":$end,"transcript":"$text"}"""
        protocol.read(turn(0, "first", true))
        assertEquals(
            listOf(StreamEvent.Final("first", endOfTurn = true), StreamEvent.Partial("sec")),
            protocol.read(turn(1, "sec", false)),
        )
        protocol.read(turn(1, "second", true))
        assertEquals(
            listOf(StreamEvent.Final("second", endOfTurn = true), StreamEvent.Finished),
            protocol.read("""{"type":"Termination","audio_duration_seconds":3}"""),
        )
    }

    @Test
    fun `soniox configures the session in its first frame and sends the key as Bearer`() {
        val protocol = SonioxStreaming(ASRProviderSetting.Soniox(apiKey = "k", language = "en"))
        assertEquals("Bearer k", protocol.request().header("Authorization"))
        val config = protocol.openMessages().single()
        assertTrue(config, config.contains(""""model":"stt-rt-v6""""))
        assertTrue(config, config.contains(""""audio_format":"pcm_s16le""""))
        assertTrue(config, config.contains(""""language_hints":["en"]"""))
        assertTrue(config, !config.contains("api_key"))
        assertEquals("", protocol.finishMessage())
    }

    @Test
    fun `soniox joins sub-word tokens and closes the utterance on the end token`() {
        val protocol = SonioxStreaming(ASRProviderSetting.Soniox(apiKey = "k"))
        assertEquals(
            listOf(StreamEvent.Partial("Hello wor")),
            protocol.read("""{"tokens":[{"text":"Hel","is_final":true},{"text":"lo","is_final":true},{"text":" wor","is_final":false}]}"""),
        )
        assertEquals(
            listOf(StreamEvent.Final("Hello world", endOfTurn = true)),
            protocol.read("""{"tokens":[{"text":" world","is_final":true},{"text":"<end>","is_final":true}]}"""),
        )
        assertEquals(
            listOf(StreamEvent.Partial("Bye"), StreamEvent.Final("Bye"), StreamEvent.Finished),
            protocol.read("""{"tokens":[{"text":"Bye","is_final":true}],"finished":true}"""),
        )
        assertEquals(
            listOf(StreamEvent.Error("Invalid API key.")),
            protocol.read("""{"error_code":401,"error_message":"Invalid API key."}"""),
        )
    }

    @Test
    fun `the transcript keeps settled text and the live tail, and turns carry their own text`() {
        val transcript = StreamTranscript()
        transcript.partial("hel")
        assertEquals("hel", transcript.text())
        transcript.final("hello")
        transcript.partial("wor")
        assertEquals("hello wor", transcript.text())
        assertEquals("turn-0" to "hello wor", transcript.endTurn())
        transcript.final("world")
        assertEquals("hello world", transcript.text())
        assertEquals("turn-1" to "world", transcript.endTurn())
    }
}
