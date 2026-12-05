package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageAspectRatio
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * X1: Gemini image models ("Nano Banana") are served by generateContent, not Imagen's :predict.
 * Generation asks for IMAGE output; an edit sends the source images as inlineData. Imagen keeps :predict.
 */
class GeminiImageRoutingTest {

    private val sent = mutableListOf<Request>()
    private val bodies = mutableListOf<String>()

    private fun provider(reply: String) = GoogleProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent += request
            bodies += Buffer().also { request.body?.writeTo(it) }.readUtf8()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val setting = ProviderSetting.Google(apiKey = "test-key")

    private fun geminiReply(vararg images: String) = """{"candidates":[{"content":{"role":"model","parts":[
        {"inlineData":{"mimeType":"image/png","data":"DRAFT"},"thought":true},
        ${images.joinToString(",") { """{"inlineData":{"mimeType":"image/png","data":"$it"}}""" }}
    ]}}]}"""

    private fun body(index: Int): JsonObject = Json.parseToJsonElement(bodies[index]).jsonObject

    @Test
    fun `imagen keeps predict`() = runBlocking {
        provider("""{"predictions":[{"bytesBase64Encoded":"QUJD"}]}""").generateImage(
            setting,
            ImageGenerationParams(model = Model(modelId = "imagen-4.0-generate-001"), prompt = "p"),
        ).toList()
        assertTrue(sent.single().url.encodedPath, sent.single().url.encodedPath.endsWith("/models/imagen-4.0-generate-001:predict"))
    }

    @Test
    fun `a gemini image model goes through generateContent and asks for an image`() = runBlocking {
        val items = provider(geminiReply("QUJD")).generateImage(
            setting,
            ImageGenerationParams(
                model = Model(modelId = "gemini-3-pro-image-preview"),
                prompt = "a nano banana",
                numOfImages = 2,
                aspectRatio = ImageAspectRatio.LANDSCAPE,
            ),
        ).toList()

        assertEquals("one call per image", 2, sent.size)
        assertTrue(sent.first().url.encodedPath, sent.first().url.encodedPath.endsWith("/models/gemini-3-pro-image-preview:generateContent"))
        val request = body(0)
        val config = request["generationConfig"]!!.jsonObject
        assertEquals("[\"IMAGE\"]", config["responseModalities"].toString())
        assertEquals("16:9", config["imageConfig"]!!.jsonObject["aspectRatio"]!!.jsonPrimitive.content)
        val parts = request["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
        assertEquals("a nano banana", parts.single().jsonObject["text"]!!.jsonPrimitive.content)
        // The draft (thought) image is skipped; the final image comes back as its base64.
        assertEquals(listOf("QUJD", "QUJD"), items.map { it.data })
        assertEquals("image/png", items.first().mimeType)
    }

    @Test
    fun `an edit sends the source images as inlineData`() = runBlocking {
        val source = File.createTempFile("source", ".png").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val items = provider(geminiReply("RURJVA==")).editImage(
            setting,
            ImageEditParams(model = Model(modelId = "gemini-2.5-flash-image"), prompt = "make it blue", images = listOf(source.absolutePath)),
        ).toList()

        assertTrue(sent.single().url.encodedPath.endsWith(":generateContent"))
        val parts = body(0)["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
        assertEquals("make it blue", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        val inline = parts[1].jsonObject["inlineData"]!!.jsonObject
        assertEquals("image/png", inline["mimeType"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), inline["data"]!!.jsonPrimitive.content)
        assertEquals(listOf("RURJVA=="), items.map { it.data })
    }

    @Test
    fun `a large gemini image is read in full, not cut at the chat limit`() = runBlocking {
        val image = "A".repeat(12 * 1024 * 1024)
        val items = provider(geminiReply(image)).generateImage(
            setting,
            ImageGenerationParams(model = Model(modelId = "gemini-3-pro-image-preview"), prompt = "p"),
        ).toList()
        assertEquals(image.length, items.single().data.length)
    }
}
