package me.rerere.videogen.image

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.videogen.media.MediaBytes
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * X3: edit-capable fal and Replicate models take his source images, as base64 data URIs in the
 * field each model's docs name. Other models (and the other services) say they can't edit.
 */
class ImageEditRequestsTest {

    private fun Request.json(): JsonObject = Json.parseToJsonElement(Buffer().also { body!!.writeTo(it) }.readUtf8()).jsonObject

    private val photo = MediaBytes(byteArrayOf(1, 2, 3), "image/png")
    private val dataUri = "data:image/png;base64,AQID"

    @Test
    fun `which models take source images`() {
        assertEquals(ImageEditField("image_urls", list = true), ImageGenerationProviderSetting.Fal("k", "fal-ai/nano-banana/edit").editField())
        assertEquals(ImageEditField("image_urls", list = true), ImageGenerationProviderSetting.Fal("k", "fal-ai/bytedance/seedream/v4/edit").editField())
        assertEquals(ImageEditField("image_url", list = false), ImageGenerationProviderSetting.Fal("k", "fal-ai/flux-pro/kontext").editField())
        assertEquals(ImageEditField("image_input", list = true), ImageGenerationProviderSetting.Replicate("k", "google/nano-banana").editField())
        assertEquals(ImageEditField("input_image", list = false), ImageGenerationProviderSetting.Replicate("k", "black-forest-labs/flux-kontext-pro").editField())
        assertNull(ImageGenerationProviderSetting.Fal("k").editField())
        assertNull(ImageGenerationProviderSetting.Replicate("k").editField())
        assertNull(ImageGenerationProviderSetting.Flux("k").editField())
        assertNull(ImageGenerationProviderSetting.Stability("k").editField())
    }

    @Test
    fun `a fal edit model gets every source image as a data uri`() {
        val setting = ImageGenerationProviderSetting.Fal(" k ", "fal-ai/nano-banana/edit")
        val request = falEditRequest(setting, setting.editField()!!, "make it blue", 2, listOf(photo, photo))
        assertEquals("https://queue.fal.run/fal-ai/nano-banana/edit", request.url.toString())
        assertEquals("Key k", request.header("Authorization"))
        val body = request.json()
        assertEquals("make it blue", body["prompt"]!!.jsonPrimitive.content)
        assertEquals(listOf(dataUri, dataUri), body["image_urls"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(2, body["num_images"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `fal kontext gets the first source image`() {
        val setting = ImageGenerationProviderSetting.Fal("k", "fal-ai/flux-pro/kontext")
        val body = falEditRequest(setting, setting.editField()!!, "p", 1, listOf(photo)).json()
        assertEquals(dataUri, body["image_url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a replicate edit model gets its own field`() {
        val banana = ImageGenerationProviderSetting.Replicate("k", "google/nano-banana")
        val bananaInput = replicateEditRequest(banana, banana.editField()!!, "p", ImageShape.SQUARE, listOf(photo)).json()["input"]!!.jsonObject
        assertEquals(listOf(dataUri), bananaInput["image_input"]!!.jsonArray.map { it.jsonPrimitive.content })

        val kontext = ImageGenerationProviderSetting.Replicate("k", "black-forest-labs/flux-kontext-pro")
        val request = replicateEditRequest(kontext, kontext.editField()!!, "p", ImageShape.SQUARE, listOf(photo))
        assertEquals("https://api.replicate.com/v1/models/black-forest-labs/flux-kontext-pro/predictions", request.url.toString())
        assertEquals(dataUri, request.json()["input"]!!.jsonObject["input_image"]!!.jsonPrimitive.content)
    }

    @Test
    fun `fix round 1, m9, fal generates through an edit model's text-to-image sibling`() {
        fun generateUrl(model: String) = falRequest(ImageGenerationProviderSetting.Fal("k", model), "a fox", ImageShape.SQUARE, 1).url.toString()
        assertEquals("https://queue.fal.run/fal-ai/nano-banana", generateUrl("fal-ai/nano-banana/edit"))
        assertEquals("https://queue.fal.run/fal-ai/bytedance/seedream/v4/text-to-image", generateUrl("fal-ai/bytedance/seedream/v4/edit"))
        assertEquals("https://queue.fal.run/fal-ai/flux-pro/kontext/text-to-image", generateUrl("fal-ai/flux-pro/kontext"))
        assertEquals("https://queue.fal.run/fal-ai/flux/schnell", generateUrl("fal-ai/flux/schnell"))
    }

    @Test
    fun `fix round 1, m9, fal edits through a text-to-image model's edit sibling`() {
        fun editUrl(model: String): String? {
            val setting = ImageGenerationProviderSetting.Fal("k", model)
            val field = setting.editField() ?: return null
            return falEditRequest(setting, field, "p", 1, listOf(photo)).url.toString()
        }
        assertEquals("https://queue.fal.run/fal-ai/nano-banana/edit", editUrl("fal-ai/nano-banana"))
        assertEquals("https://queue.fal.run/fal-ai/bytedance/seedream/v4/edit", editUrl("fal-ai/bytedance/seedream/v4/text-to-image"))
        assertEquals("https://queue.fal.run/fal-ai/flux-pro/kontext", editUrl("fal-ai/flux-pro/kontext/text-to-image"))
        assertNull("no edit sibling: it says it can't", editUrl("fal-ai/flux/schnell"))
    }

    @Test
    fun `fix round 2, N4, only edit siblings fal documents are used`() {
        fun editField(model: String) = ImageGenerationProviderSetting.Fal("k", model).editField()
        assertNull("not guessed from a version segment", editField("fal-ai/recraft/v3/text-to-image"))
        assertNull(editField("fal-ai/bytedance/seedream/v3/text-to-image"))
        assertEquals(ImageEditField("image_urls", list = true), editField("fal-ai/bytedance/seedream/v4/text-to-image"))
        assertEquals("fal-ai/bytedance/seedream/v4.5/edit", falEditModel("fal-ai/bytedance/seedream/v4.5/text-to-image"))
        assertEquals("fal-ai/bytedance/seedream/v4.5/text-to-image", falGenerateModel("fal-ai/bytedance/seedream/v4.5/edit"))
        assertEquals("an unknown edit id generates as itself, as before", "fal-ai/some-model/v2/edit", falGenerateModel("fal-ai/some-model/v2/edit"))
    }

    @Test
    fun `carry-over NEW-3, nano-banana-pro generates and edits through its own pair`() {
        val generate = falRequest(ImageGenerationProviderSetting.Fal("k", "fal-ai/nano-banana-pro/edit"), "a fox", ImageShape.SQUARE, 1)
        assertEquals("https://queue.fal.run/fal-ai/nano-banana-pro", generate.url.toString())
        val pro = ImageGenerationProviderSetting.Fal("k", "fal-ai/nano-banana-pro")
        val edit = falEditRequest(pro, pro.editField()!!, "p", 1, listOf(photo))
        assertEquals("https://queue.fal.run/fal-ai/nano-banana-pro/edit", edit.url.toString())
    }
}
