package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.DEFAULT_AUTO_MODEL_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomQuickLimits
import me.rerere.rikkahub.room.roomQuickModel
import me.rerere.rikkahub.service.compactsChatOn
import me.rerere.rikkahub.service.resolveCompressionModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Side calls stay off a model on the phone: its engine keeps one chat's prompt, and reading a long
 * chat again takes minutes there. Optional helpers skip it, stand-in picks never land on it, a
 * chat on it is summarised only by a compression model he chose off the phone, and a failed read
 * of it is retried once.
 */
class OnDeviceRoutingTest {

    private val local = Model(modelId = "local-3b.gguf", displayName = "Local 3B")
    private val litert = Model(modelId = "local-2b.litertlm", displayName = "Local 2B")
    private val cloud = Model(modelId = "cloud-chat", displayName = "Cloud")
    private val fastCloud = Model(modelId = "cloud-fast", displayName = "Cloud fast")
    private val llamaCpp = ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(local))
    private val liteRt = ProviderSetting.LiteRtLocal(enabled = true, models = listOf(litert))
    private val openAi = ProviderSetting.OpenAI(name = "Cloud", models = listOf(cloud, fastCloud))
    private val assistant = Assistant(name = "Mira")

    private fun settings(
        chat: Model,
        fast: Model? = null,
        compress: Model? = null,
        providers: List<ProviderSetting> = listOf(openAi, llamaCpp, liteRt),
    ) = Settings(
        providers = providers,
        assistants = listOf(assistant),
        assistantId = assistant.id,
        chatModelId = chat.id,
        // An id that resolves to nothing: no fast model was picked.
        fastModelId = fast?.id ?: Uuid.random(),
        compressModelId = compress?.id ?: DEFAULT_AUTO_MODEL_ID,
    )

    @Test
    fun `only the app's own engines count as on the phone`() {
        assertTrue(llamaCpp.isOnDevice())
        assertTrue(liteRt.isOnDevice())
        assertFalse(openAi.isOnDevice())
        // AICore is the system's own service, with its own runtime.
        assertFalse(ProviderSetting.AICore().isOnDevice())
        val s = settings(chat = local)
        assertTrue(local.isOnDevice(s))
        assertTrue(litert.isOnDevice(s))
        assertFalse(cloud.isOnDevice(s))
    }

    @Test
    fun `planning and reflection never run on a model on the phone`() {
        // No fast model: the chat's own model would be asked, and it is on the phone.
        assertNull(optionalHelperModel(settings(chat = local), fallback = local))
        // A fast model on the phone is skipped too, even for a chat in the cloud.
        assertNull(optionalHelperModel(settings(chat = cloud, fast = litert), fallback = cloud))
        // A fast model in the cloud does the work for a chat on the phone.
        assertEquals(fastCloud.id, optionalHelperModel(settings(chat = local, fast = fastCloud), fallback = local)?.first?.id)
        // A chat in the cloud with no fast model asks its own model, as before.
        assertEquals(cloud.id, optionalHelperModel(settings(chat = cloud), fallback = cloud)?.first?.id)
    }

    @Test
    fun `a stream to a model on the phone is retried once at most`() {
        assertEquals(1, streamRetriesFor(llamaCpp, configured = 5))
        assertEquals(1, streamRetriesFor(liteRt, configured = 5))
        assertEquals("auto-retry off stays off", 0, streamRetriesFor(llamaCpp, configured = 0))
        assertEquals("a cloud model keeps the setting", 5, streamRetriesFor(openAi, configured = 5))
    }

    @Test
    fun `the compression model's stand-ins are never on the phone`() {
        // Auto, with the current chat model on the phone: a cloud model summarises.
        assertEquals(cloud.id, resolveCompressionModel(settings(chat = local))?.id)
        // Nothing but models on the phone: no summary model at all.
        assertNull(resolveCompressionModel(settings(chat = local, providers = listOf(llamaCpp, liteRt))))
        // One he picked on the phone is his choice; the busy check guards the call itself.
        assertEquals(litert.id, resolveCompressionModel(settings(chat = cloud, compress = litert))?.id)
    }

    @Test
    fun `a chat on the phone is summarised only by a compression model he picked off the phone`() {
        assertFalse("Auto", compactsChatOn(settings(chat = local), local))
        assertTrue("picked, in the cloud", compactsChatOn(settings(chat = local, compress = fastCloud), local))
        assertFalse("picked, on the phone", compactsChatOn(settings(chat = local, compress = litert), local))
        val off = openAi.copy(enabled = false)
        assertFalse(
            "picked, but its provider is off",
            compactsChatOn(settings(chat = local, compress = fastCloud, providers = listOf(off, llamaCpp)), local),
        )
        // A chat in the cloud keeps every way to a summary it had.
        assertTrue(compactsChatOn(settings(chat = cloud), cloud))
        assertTrue(compactsChatOn(settings(chat = cloud), null))
    }

    @Test
    fun `a room's short calls do not fall back to a member's model on the phone`() {
        val limits = RoomQuickLimits(
            fastTimeoutMs = 4_000L,
            ownTimeoutMs = 9_000L,
            tokens = 160,
            thinkingTimeoutMs = 20_000L,
            thinkingTokens = 1_500,
        )
        assertNull(roomQuickModel(settings(chat = local), local.id, limits))
        // A fast model in the cloud still runs them for that member.
        assertEquals(fastCloud.id, roomQuickModel(settings(chat = local, fast = fastCloud), local.id, limits)?.model?.id)
        // A member in the cloud keeps its own model.
        assertEquals(cloud.id, roomQuickModel(settings(chat = cloud), cloud.id, limits)?.model?.id)
    }
}
