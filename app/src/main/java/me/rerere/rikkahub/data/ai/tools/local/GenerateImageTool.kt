package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.media.settle
import me.rerere.rikkahub.data.ai.tools.withEffect
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.media.GeneratedMediaStore
import me.rerere.rikkahub.data.ai.media.MediaSpendLedger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.videogen.image.vendor
import kotlinx.coroutines.flow.first
import kotlin.coroutines.cancellation.CancellationException

/**
 * `generate_image` — generate images through the user-configured image model (Settings ->
 * the model picked on the ImgGen page) and surface them inline in the chat. Saves every
 * final frame through [GeneratedMediaStore] so the gallery shows chat-generated images
 * alongside manual ones.
 *
 * Approval-gated by name (ToolApprovalDefaults.ALWAYS_ASK): each call spends money on a
 * remote provider and posts the prompt to it.
 */
fun generateImageTool(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    filesManager: FilesManager,
    genMediaRepository: GenMediaRepository,
    callerConversationId: String? = null,
    videoGenRepository: me.rerere.rikkahub.videogen.VideoGenRepository? = null,
    mediaLedger: me.rerere.rikkahub.data.ai.media.MediaLedger? = null,
): Tool = Tool(
    name = "generate_image",
    description = "Generate one or more images from a text prompt using the user's configured image model. " +
        "The images are shown inline in the chat and saved to the gallery. " +
        "Use for: creating pictures, illustrations, logos, wallpapers. Not for editing an existing image (use edit_image).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("prompt", buildJsonObject {
                    put("type", "string")
                    put("description", "What to generate. Be specific about subject, style and composition.")
                })
                put("aspect_ratio", buildJsonObject {
                    put("type", "string")
                    put("description", "One of: square, landscape, portrait. Default square.")
                })
                put("count", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many images to generate, 1-4. Default 1.")
                })
            },
            required = listOf("prompt"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull
        if (prompt.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_prompt", "prompt is required"))
        }
        val count = (obj["count"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 4)
        val aspect = parseAspectRatio(obj["aspect_ratio"]?.jsonPrimitive?.contentOrNull)
            ?: return@Tool fmTextPart(fmErrEnvelope(
                "bad_aspect_ratio",
                "aspect_ratio must be one of: square, landscape, portrait",
            ))
        // His daily cap (Settings -> Video generation) is checked and a slot reserved before anything is spent.
        val hold = mediaLedger?.hold(callerConversationId, "image", count)
        if (hold is me.rerere.rikkahub.data.ai.media.MediaHold.Refused) {
            return@Tool fmTextPart(fmErrEnvelope("daily_cap_reached", hold.reason))
        }
        val paid = me.rerere.rikkahub.data.ai.media.PaidOutput()

        try {
            // A service chosen in Settings -> Image generation takes over from the chat model.
            videoGenRepository?.imageService()?.let { service ->
                return@Tool generateWithImageService(
                    service, prompt, aspect, count, videoGenRepository, filesManager, genMediaRepository, callerConversationId,
                ).also { parts -> paid.made(parts.count { it is UIMessagePart.Image }, "${service.vendor} \u00b7 ${service.model}") }
            }
            val settings = settingsStore.settingsFlowRaw.first()
            val target = resolveImageGenTarget(settings)
            if (target !is ImageGenTarget.Ready) {
                val (code, detail) = imageGenTargetError(target)
                return@Tool fmTextPart(fmErrEnvelope(code, detail))
            }
            val model = target.model
            val provider = target.provider

            val params = ImageGenerationParams(
                model = model,
                prompt = prompt,
                numOfImages = count,
                aspectRatio = aspect,
                customHeaders = model.customHeaders,
                customBody = model.customBodies,
            )

            val parts = mutableListOf<UIMessagePart>()
            val savedPaths = mutableListOf<String>()
            providerManager.getProviderByType(provider).generateImage(provider, params).collect { item ->
                if (!item.partial) {
                    val file = GeneratedMediaStore.saveImageToStorage(
                        filesManager = filesManager,
                        genMediaRepository = genMediaRepository,
                        item = item,
                        prompt = prompt,
                        modelName = model.displayName,
                        index = savedPaths.size,
                        type = GenMediaEntity.TYPE_IMAGE_GENERATION,
                    )
                    savedPaths.add(file.absolutePath)
                    parts.add(UIMessagePart.Image(url = "file://${file.absolutePath}"))
                }
            }
            if (parts.isEmpty()) {
                return@Tool fmTextPart(fmErrEnvelope("no_output", "The provider returned no final image."))
            }
            // Paid media calls ride outside token counts.
            MediaSpendLedger.record(callerConversationId, "image", savedPaths.size)
            paid.made(savedPaths.size, model.displayName)
            // The saved files ARE the readback: a provider can return bytes
            // that never make it to storage. Check each path exists and is non-empty.
            val verifiedCount = savedPaths.count { p ->
                val f = java.io.File(p)
                f.isFile && f.length() > 0
            }
            val effect = when {
                savedPaths.isEmpty() -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                verifiedCount == savedPaths.size -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                verifiedCount > 0 -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                // No path is a readable file (e.g. content:// URIs): the effect is unobservable here.
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            }
            parts.add(UIMessagePart.Text(buildJsonObject {
                put("count", savedPaths.size)
                put("model", model.displayName)
                put("paths", savedPaths.joinToString(", "))
                put("files_verified", verifiedCount)
            }.withEffect(effect).toString()))
            parts
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fmTextPart(fmErrEnvelope("generation_failed", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(e.message)))
        } finally {
            // After the paid call: the reserved slot becomes what it made, or is given back.
            mediaLedger.settle(hold, paid)
        }
    },
)

internal fun shapeFor(aspect: ImageAspectRatio): me.rerere.videogen.image.ImageShape = when (aspect) {
    ImageAspectRatio.LANDSCAPE -> me.rerere.videogen.image.ImageShape.LANDSCAPE
    ImageAspectRatio.PORTRAIT -> me.rerere.videogen.image.ImageShape.PORTRAIT
    else -> me.rerere.videogen.image.ImageShape.SQUARE
}

private suspend fun generateWithImageService(
    service: me.rerere.videogen.image.ImageGenerationProviderSetting,
    prompt: String,
    aspect: ImageAspectRatio,
    count: Int,
    videoGenRepository: me.rerere.rikkahub.videogen.VideoGenRepository,
    filesManager: FilesManager,
    genMediaRepository: GenMediaRepository,
    callerConversationId: String?,
): List<UIMessagePart> {
    val images = videoGenRepository.generateImages(service, prompt, shapeFor(aspect), count)
    return serviceImageParts(
        service, images, prompt, GenMediaEntity.TYPE_IMAGE_GENERATION, null, "image",
        filesManager, genMediaRepository, callerConversationId,
    )
}

/**
 * A dedicated service's [images] saved to the gallery ([type], with [sourcePaths] for an edit),
 * counted in the media ledger as [ledgerKind], and returned as Image parts plus a verified result.
 */
internal suspend fun serviceImageParts(
    service: me.rerere.videogen.image.ImageGenerationProviderSetting,
    images: List<me.rerere.videogen.media.MediaBytes>,
    prompt: String,
    type: String,
    sourcePaths: String?,
    ledgerKind: String,
    filesManager: FilesManager,
    genMediaRepository: GenMediaRepository,
    callerConversationId: String?,
): List<UIMessagePart> {
    val label = "${service.vendor} \u00b7 ${service.model}"
    val parts = mutableListOf<UIMessagePart>()
    val savedPaths = mutableListOf<String>()
    images.forEach { image ->
        val file = GeneratedMediaStore.saveImageToStorage(
            filesManager = filesManager,
            genMediaRepository = genMediaRepository,
            item = me.rerere.ai.ui.ImageGenerationItem(
                data = java.util.Base64.getEncoder().encodeToString(image.bytes),
                mimeType = image.mimeType,
            ),
            prompt = prompt,
            modelName = label,
            index = savedPaths.size,
            type = type,
            sourcePaths = sourcePaths,
        )
        savedPaths.add(file.absolutePath)
        parts.add(UIMessagePart.Image(url = "file://${file.absolutePath}"))
    }
    if (parts.isEmpty()) return fmTextPart(fmErrEnvelope("no_output", "${service.vendor} returned no image."))
    MediaSpendLedger.record(callerConversationId, ledgerKind, savedPaths.size)
    val verifiedCount = savedPaths.count { p -> java.io.File(p).let { it.isFile && it.length() > 0 } }
    val effect = if (verifiedCount == savedPaths.size) {
        me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
    } else {
        me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
    }
    parts.add(UIMessagePart.Text(buildJsonObject {
        put("count", savedPaths.size)
        put("model", label)
        put("paths", savedPaths.joinToString(", "))
        put("files_verified", verifiedCount)
    }.withEffect(effect).toString()))
    return parts
}

/** Lenient aspect-ratio parse: null (unspecified) maps to SQUARE; unknown strings fail. */
internal fun parseAspectRatio(raw: String?): ImageAspectRatio? = when (raw?.trim()?.lowercase()) {
    null, "", "square", "1:1" -> ImageAspectRatio.SQUARE
    "landscape", "16:9", "3:2" -> ImageAspectRatio.LANDSCAPE
    "portrait", "9:16", "2:3" -> ImageAspectRatio.PORTRAIT
    else -> null
}

/** Where an image generation call will run, or why it cannot. Pure + unit-tested. */
internal sealed interface ImageGenTarget {
    data class Ready(val model: me.rerere.ai.provider.Model, val provider: me.rerere.ai.provider.ProviderSetting) : ImageGenTarget
    data object NoModel : ImageGenTarget
    data object NoProvider : ImageGenTarget
    data class Disabled(val providerName: String) : ImageGenTarget
}

internal fun resolveImageGenTarget(settings: me.rerere.rikkahub.data.datastore.Settings): ImageGenTarget {
    val model = settings.findModelById(settings.imageGenerationModelId) ?: return ImageGenTarget.NoModel
    val provider = model.findProvider(settings.providers) ?: return ImageGenTarget.NoProvider
    if (!provider.enabled) return ImageGenTarget.Disabled(provider.name)
    return ImageGenTarget.Ready(model, provider)
}

internal fun imageGenTargetError(target: ImageGenTarget): Pair<String, String> = when (target) {
    ImageGenTarget.NoModel ->
        "no_image_model" to "No image generation model is selected. Pick one in the app's image generation page first."
    ImageGenTarget.NoProvider ->
        "provider_not_found" to "The image model's provider is not configured."
    is ImageGenTarget.Disabled ->
        "provider_disabled" to "Provider '${target.providerName}' is disabled. Re-enable it in Settings or pick another model."
    is ImageGenTarget.Ready ->
        "ok" to "ok"
}
