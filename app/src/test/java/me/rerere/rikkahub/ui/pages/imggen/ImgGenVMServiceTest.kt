package me.rerere.rikkahub.ui.pages.imggen

import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.videogen.image.ImageGenerationProviderSetting
import me.rerere.videogen.media.MediaBytes
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * X3: the image service he chose in Settings -> Image generation is an option on the Images page
 * (it was reachable only through the assistant's generate_image), used unless he switches the
 * page back to the chat model. Its images land in the gallery like the chat model's.
 */
class ImgGenVMServiceTest {

    private val flux = ImageGenerationProviderSetting.Flux("k")
    private val falEdit = ImageGenerationProviderSetting.Fal("k", "fal-ai/nano-banana/edit")

    @Test
    fun `with no service chosen the page uses the chat model`() {
        assertEquals(ImagePageRoute.ChatModel, imagePageRoute(service = null, useService = true, editing = false))
        assertEquals(ImagePageRoute.ChatModel, imagePageRoute(service = null, useService = true, editing = true))
    }

    @Test
    fun `a chosen service is used unless he switches the page to the chat model`() {
        assertEquals(ImagePageRoute.Service(flux), imagePageRoute(flux, useService = true, editing = false))
        assertEquals(ImagePageRoute.ChatModel, imagePageRoute(flux, useService = false, editing = false))
    }

    @Test
    fun `an edit goes to the service only when its model takes source images`() {
        assertEquals(ImagePageRoute.Service(falEdit), imagePageRoute(falEdit, useService = true, editing = true))
        assertEquals(ImagePageRoute.ServiceCantEdit(flux), imagePageRoute(flux, useService = true, editing = true))
    }

    @Test
    fun `service images become gallery items under the service's name`() {
        assertEquals(
            listOf(ImageGenerationItem(data = "AQID", mimeType = "image/png")),
            serviceImageItems(listOf(MediaBytes(byteArrayOf(1, 2, 3), "image/png"))),
        )
        assertEquals("FLUX · flux-2-pro-preview", serviceLabel(flux))
    }
}
