package me.rerere.videogen.image

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.videogen.media.MediaGenerationException
import me.rerere.videogen.media.isOnHost
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenerationRequestsTest {

    private fun Request.bodyText(): String = Buffer().also { body!!.writeTo(it) }.readUtf8()
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `flux posts width and height to its model endpoint with x-key`() {
        val request = fluxRequest(ImageGenerationProviderSetting.Flux(" k "), "a fox", ImageShape.LANDSCAPE)
        assertEquals("https://api.bfl.ai/v1/flux-2-pro-preview", request.url.toString())
        assertEquals("k", request.header("x-key"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""width":1344""") && body.contains(""""height":768"""))
    }

    @Test
    fun `flux polling reads Ready, moderation and waiting states`() {
        assertEquals(JobState.Done(listOf("https://delivery.bfl.ai/x.png")), fluxState(json("""{"status":"Ready","result":{"sample":"https://delivery.bfl.ai/x.png"}}""")))
        assertTrue(fluxState(json("""{"status":"Content Moderated"}""")) is JobState.Failed)
        assertEquals(JobState.Waiting, fluxState(json("""{"status":"Pending"}""")))
    }

    @Test
    fun `ideogram sends a multipart form with an x-style aspect ratio`() {
        val request = ideogramRequest(ImageGenerationProviderSetting.Ideogram("k"), "a fox", ImageShape.PORTRAIT, 2)
        assertEquals("https://api.ideogram.ai/v2/image/generate/ideogram-3", request.url.toString())
        assertEquals("k", request.header("Api-Key"))
        val body = request.bodyText()
        assertTrue(body, body.contains("9x16") && body.contains("name=\"num_images\""))
        assertEquals(
            listOf("https://ideogram.ai/a.png"),
            ideogramUrls(json("""{"generation_id":"g","seed":1,"data":[{"url":"https://ideogram.ai/a.png","is_image_safe":true},{"url":"","is_image_safe":false}]}""")),
        )
    }

    @Test
    fun `recraft asks for urls in the w colon h size`() {
        val request = recraftRequest(ImageGenerationProviderSetting.Recraft("k"), "a fox", ImageShape.SQUARE, 1)
        assertEquals("https://external.api.recraft.ai/v1/images/generations", request.url.toString())
        assertEquals("Bearer k", request.header("Authorization"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""size":"1:1"""") && body.contains(""""model":"recraftv4_1"""") && body.contains(""""response_format":"url""""))
        assertEquals(listOf("https://img.recraft.ai/a.png"), dataUrls(json("""{"data":[{"url":"https://img.recraft.ai/a.png"}]}""")))
    }

    @Test
    fun `stability wants the raw image back`() {
        val request = stabilityRequest(ImageGenerationProviderSetting.Stability("k", "core"), "a fox", ImageShape.LANDSCAPE)
        assertEquals("https://api.stability.ai/v2beta/stable-image/generate/core", request.url.toString())
        assertEquals("image/*", request.header("Accept"))
        assertTrue(request.bodyText().contains("16:9"))
    }

    @Test
    fun `fal queues any model id with the Key scheme`() {
        val request = falRequest(ImageGenerationProviderSetting.Fal("k", "fal-ai/flux-pro/v1.1"), "a fox", ImageShape.PORTRAIT, 3)
        assertEquals("https://queue.fal.run/fal-ai/flux-pro/v1.1", request.url.toString())
        assertEquals("Key k", request.header("Authorization"))
        val body = request.bodyText()
        assertTrue(body, body.contains(""""image_size":"portrait_16_9"""") && body.contains(""""num_images":3"""))
        assertEquals(listOf("https://fal.media/a.png"), falUrls(json("""{"images":[{"url":"https://fal.media/a.png","content_type":"image/png"}]}""")))
    }

    @Test
    fun `replicate runs an owner slash name model and reads either output shape`() {
        val request = replicateRequest(ImageGenerationProviderSetting.Replicate("k"), "a fox", ImageShape.SQUARE, 1)
        assertEquals("https://api.replicate.com/v1/models/black-forest-labs/flux-schnell/predictions", request.url.toString())
        assertEquals("wait=60", request.header("Prefer"))
        assertTrue(request.bodyText().contains(""""input":{"prompt":"a fox""""))
        assertEquals(JobState.Done(listOf("https://replicate.delivery/a.png")), replicateState(json("""{"status":"succeeded","output":["https://replicate.delivery/a.png"]}""")))
        assertEquals(JobState.Done(listOf("https://replicate.delivery/b.png")), replicateState(json("""{"status":"succeeded","output":"https://replicate.delivery/b.png"}""")))
        assertEquals(JobState.Failed("NSFW"), replicateState(json("""{"status":"failed","error":"NSFW"}""")))
        assertEquals(JobState.Waiting, replicateState(json("""{"status":"processing"}""")))
        assertThrows(MediaGenerationException::class.java) {
            replicateRequest(ImageGenerationProviderSetting.Replicate("k", "just-a-name"), "a fox", ImageShape.SQUARE, 1)
        }
    }

    @Test
    fun `a key only follows a polling address on the vendor's own https host`() {
        assertTrue(isOnHost("https://api.us1.bfl.ai/v1/get_result?id=1", "bfl.ai"))
        assertTrue(isOnHost("https://queue.fal.run/fal-ai/flux/requests/1/status", "fal.run"))
        assertTrue(!isOnHost("https://evil.example/bfl.ai", "bfl.ai"))
        assertTrue(!isOnHost("https://notbfl.ai/x", "bfl.ai"))
        assertTrue(!isOnHost("http://api.bfl.ai/x", "bfl.ai"))
    }
}
