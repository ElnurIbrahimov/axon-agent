package me.rerere.videogen.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.Request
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
}
