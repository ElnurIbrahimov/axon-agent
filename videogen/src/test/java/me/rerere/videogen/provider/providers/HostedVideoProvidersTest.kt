package me.rerere.videogen.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.model.VideoGenerationTask
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedVideoProvidersTest {

    private fun Request.bodyText(): String = Buffer().also { body!!.writeTo(it) }.readUtf8()
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `runway sends its version header and maps ratio and duration into range`() {
        val request = runwayCreateRequest(
            VideoGenerationProviderSetting.Runway(apiKey = "k"),
            VideoGenerationRequest(prompt = "a fox", aspectRatio = "9:16", durationSeconds = 30),
        )
        assertEquals("https://api.dev.runwayml.com/v1/text_to_video", request.url.toString())
        assertEquals(RUNWAY_VERSION, request.header("X-Runway-Version"))
        assertEquals("Bearer k", request.header("Authorization"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""ratio":"720:1280"""") && body.contains(""""duration":10""") && body.contains(""""promptText":"a fox""""))
    }

    @Test
    fun `runway task states and outputs`() {
        val done = parseRunwayTask(json("""{"id":"t1","status":"SUCCEEDED","output":["https://dnznrvs05pmza.cloudfront.net/v.mp4"]}"""), "gen4.5")
        assertEquals(VideoGenerationStatus.SUCCEEDED, done.status)
        assertEquals("https://dnznrvs05pmza.cloudfront.net/v.mp4", done.outputs.single().url)
        assertEquals(VideoGenerationStatus.QUEUED, parseRunwayTask(json("""{"id":"t1","status":"THROTTLED"}"""), "gen4.5").status)
        val failed = parseRunwayTask(json("""{"id":"t1","status":"FAILED","failure":"bad prompt","failureCode":"SAFETY"}"""), "gen4.5")
        assertEquals(VideoGenerationStatus.FAILED, failed.status)
        assertEquals("bad prompt", failed.error?.message)
    }

    @Test
    fun `luma keeps documented ratios and picks the nearer duration`() {
        val body = lumaCreateRequest(
            VideoGenerationProviderSetting.Luma(apiKey = "k"),
            VideoGenerationRequest(prompt = "a fox", aspectRatio = "5:4", resolution = "1080P", durationSeconds = 8),
        ).bodyText()
        assertTrue(body, body.contains(""""aspect_ratio":"16:9"""") && body.contains(""""resolution":"1080p"""") && body.contains(""""duration":"9s"""") && body.contains(""""model":"ray-2""""))
        val done = parseLumaGeneration(json("""{"id":"g1","state":"completed","assets":{"video":"https://storage.cdn-luma.com/v.mp4"}}"""), "ray-2")
        assertEquals(VideoGenerationStatus.SUCCEEDED, done.status)
        assertEquals("https://storage.cdn-luma.com/v.mp4", done.outputs.single().url)
        assertEquals(VideoGenerationStatus.RUNNING, parseLumaGeneration(json("""{"id":"g1","state":"dreaming"}"""), "ray-2").status)
        assertEquals("moderation", parseLumaGeneration(json("""{"id":"g1","state":"failed","failure_reason":"moderation"}"""), "ray-2").error?.message)
    }

    @Test
    fun `fal submits to the full model path but polls under owner and app`() {
        val setting = VideoGenerationProviderSetting.Fal(apiKey = "k")
        val request = falVideoCreateRequest(setting, VideoGenerationRequest(prompt = "a fox", aspectRatio = "1:1", durationSeconds = 20))
        assertEquals("https://queue.fal.run/fal-ai/kling-video/v3/pro/text-to-video", request.url.toString())
        assertEquals("Key k", request.header("Authorization"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""aspect_ratio":"1:1"""") && body.contains(""""duration":"15""""))
        assertEquals("https://queue.fal.run/fal-ai/kling-video/requests/r1/status", falRequestUrl(setting.model, "r1", status = true).toString())
        assertEquals("https://queue.fal.run/fal-ai/kling-video/requests/r1", falRequestUrl(setting.model, "r1", status = false).toString())
        val done = parseFalVideoResult(json("""{"video":{"url":"https://v3b.fal.media/v.mp4","content_type":"video/mp4"}}"""), "r1", setting.model)
        assertEquals(VideoGenerationStatus.SUCCEEDED, done.status)
        assertEquals("https://v3b.fal.media/v.mp4", done.outputs.single().url)
    }

    /** What a poll of a fal job reads when its status is COMPLETED and the result call answers [code]. */
    private fun falPoll(code: Int): Result<VideoGenerationTask> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val status = chain.request().url.encodedPath.endsWith("/status")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (status) 200 else code).message("answer")
                .body((if (status) """{"status":"COMPLETED"}""" else """{"detail":"why"}""").toResponseBody())
                .build()
        }.build()
        return runBlocking { FalVideoGenerationProvider(client).query(VideoGenerationProviderSetting.Fal(apiKey = "k"), "r1") }
    }

    @Test
    fun `a brief fal problem on the result call says ask again, not that the video failed`() {
        for (code in listOf(429, 503, 500, 401, 402, 403, 408, 409, 425)) {
            val failure = falPoll(code).exceptionOrNull()
            assertEquals("$code", code, (failure as? VideoGenerationApiException)?.statusCode)
        }
    }

    @Test
    fun `fal refusing the request itself is a failed video`() {
        for (code in listOf(422, 400, 404)) {
            assertEquals("$code", VideoGenerationStatus.FAILED, falPoll(code).getOrThrow().status)
        }
    }
}
