package me.rerere.videogen.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import me.rerere.videogen.model.ImageRole
import me.rerere.videogen.model.VideoGenerationInput
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.provider.VideoGenerationProviderSetting
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * X5, "animate this photo": the photo goes to each vendor as its first frame, as a base64 data URI,
 * in the place each vendor's docs name. A vendor that can't take one says so before spending.
 */
class ImageToVideoRequestTest {

    private fun Request.json(): JsonObject = Json.parseToJsonElement(Buffer().also { body!!.writeTo(it) }.readUtf8()).jsonObject

    private val photo = "data:image/jpeg;base64,/9j/AAAA"
    private val animate = VideoGenerationRequest(
        prompt = "she turns and smiles",
        inputs = listOf(VideoGenerationInput.Image(url = photo, role = ImageRole.FIRST_FRAME)),
        durationSeconds = 5,
    )
    private val client = OkHttpClient()

    @Test
    fun `aliyun gets the photo as the first frame in input media`() {
        val body = AliyunVideoGenerationProvider(client).buildCreateBody(VideoGenerationProviderSetting.Aliyun(apiKey = "k"), animate)
        val media = body["input"]!!.jsonObject["media"]!!.jsonArray.single().jsonObject
        assertEquals("first_frame", media["type"]!!.jsonPrimitive.content)
        assertEquals(photo, media["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `minimax gets the photo as an image_url content item with the first_frame role`() {
        val body = MiniMaxVideoGenerationProvider(client).buildCreateBody(VideoGenerationProviderSetting.MiniMax(apiKey = "k"), animate)
        val image = body["content"]!!.jsonArray.map { it.jsonObject }.single { it["type"]!!.jsonPrimitive.content == "image_url" }
        assertEquals(photo, image["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("first_frame", image["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `volcengine gets the photo as an image_url content item with the first_frame role`() {
        val body = VolcengineVideoGenerationProvider(client).buildCreateBody(VideoGenerationProviderSetting.Volcengine(apiKey = "k"), animate)
        val image = body["content"]!!.jsonArray.map { it.jsonObject }.single { it["type"]!!.jsonPrimitive.content == "image_url" }
        assertEquals(photo, image["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("first_frame", image["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `fal swaps to the model's image-to-video endpoint and names the image as that model does`() {
        val kling = falVideoCreateRequest(VideoGenerationProviderSetting.Fal(apiKey = "k"), animate)
        assertEquals("https://queue.fal.run/fal-ai/kling-video/v3/pro/image-to-video", kling.url.toString())
        assertEquals(photo, kling.json()["start_image_url"]!!.jsonPrimitive.content)

        val hailuo = falVideoCreateRequest(
            VideoGenerationProviderSetting.Fal(apiKey = "k", model = "fal-ai/minimax/hailuo-02/standard/image-to-video"),
            animate,
        )
        assertEquals("https://queue.fal.run/fal-ai/minimax/hailuo-02/standard/image-to-video", hailuo.url.toString())
        assertEquals(photo, hailuo.json()["image_url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a fal model with no image-to-video endpoint says it can't take a photo`() {
        val failure = runCatching {
            falVideoCreateRequest(VideoGenerationProviderSetting.Fal(apiKey = "k", model = "fal-ai/some-video-model"), animate)
        }.exceptionOrNull()
        assertTrue("got $failure", failure?.message.orEmpty().contains("can't take a photo"))
    }

    @Test
    fun `runway animates through image_to_video with the photo as promptImage`() {
        val request = runwayCreateRequest(VideoGenerationProviderSetting.Runway(apiKey = "k"), animate)
        assertEquals("https://api.dev.runwayml.com/v1/image_to_video", request.url.toString())
        val body = request.json()
        assertEquals(photo, body["promptImage"]!!.jsonPrimitive.content)
        assertEquals("she turns and smiles", body["promptText"]!!.jsonPrimitive.content)
        assertEquals("gen4.5", body["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `runway refuses a photo over its 5 MB data URI limit`() {
        val huge = animate.copy(inputs = listOf(VideoGenerationInput.Image(url = "data:image/jpeg;base64," + "A".repeat(5 * 1024 * 1024), role = ImageRole.FIRST_FRAME)))
        val failure = runCatching { runwayCreateRequest(VideoGenerationProviderSetting.Runway(apiKey = "k"), huge) }.exceptionOrNull()
        assertTrue("got $failure", failure?.message.orEmpty().contains("5 MB"))
    }

    @Test
    fun `luma says it can't take a photo instead of dropping it`() {
        val failure = runCatching { lumaCreateRequest(VideoGenerationProviderSetting.Luma(apiKey = "k"), animate) }.exceptionOrNull()
        assertTrue("got $failure", failure?.message.orEmpty().contains("can't take a photo"))
    }

    @Test
    fun `a text-only request is unchanged`() {
        val text = VideoGenerationRequest(prompt = "a fox")
        assertTrue(runwayCreateRequest(VideoGenerationProviderSetting.Runway(apiKey = "k"), text).url.toString().endsWith("/v1/text_to_video"))
        assertFalse(falVideoCreateRequest(VideoGenerationProviderSetting.Fal(apiKey = "k"), text).json().containsKey("start_image_url"))
    }
}
