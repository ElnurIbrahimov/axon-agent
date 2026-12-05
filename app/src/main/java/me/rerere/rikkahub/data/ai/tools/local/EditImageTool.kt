package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.media.settle
import me.rerere.videogen.image.editField
import me.rerere.videogen.image.vendor
import me.rerere.rikkahub.data.ai.tools.withEffect
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.media.GeneratedMediaStore
import me.rerere.rikkahub.data.ai.media.MediaSpendLedger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * `edit_image` — edit / restyle / transform existing image files with the user's configured
 * image model. Source paths are validated (existence + [PathSafetyGuard]) before the bytes
 * are sent to the provider, because the sources are uploaded as part of the edit request.
 *
 * Approval-gated by name (ToolApprovalDefaults.ALWAYS_ASK): each call spends money on a
 * remote provider and uploads the source image to it.
 */
fun editImageTool(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    filesManager: FilesManager,
    genMediaRepository: GenMediaRepository,
    callerConversationId: String? = null,
    videoGenRepository: me.rerere.rikkahub.videogen.VideoGenRepository? = null,
    mediaLedger: me.rerere.rikkahub.data.ai.media.MediaLedger? = null,
): Tool = Tool(
    name = "edit_image",
    description = "Edit one or more existing images with a text instruction (restyle, combine, remove/add elements). " +
        "Provide absolute file paths or ~/... workspace paths to the source images. " +
        "Uses the image service chosen in Settings when its model can edit (a fal .../edit or Kontext model, " +
        "Replicate nano-banana or flux-kontext), otherwise the chat image model. " +
        "The edited result is shown inline in the chat and saved to the gallery.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("prompt", buildJsonObject {
                    put("type", "string")
                    put("description", "The edit instruction, e.g. 'make it look like a watercolor painting'.")
                })
                put("source_image_paths", buildJsonObject {
                    put("type", "array")
                    put("description", "1-16 paths to existing image files to edit.")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("aspect_ratio", buildJsonObject {
                    put("type", "string")
                    put("description", "One of: square, landscape, portrait. Default square.")
                })
                put("count", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many variants to generate, 1-4. Default 1.")
                })
            },
            required = listOf("prompt", "source_image_paths"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull
        if (prompt.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_prompt", "prompt is required"))
        }
        val rawPaths = obj["source_image_paths"]?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.filter { it.isNotBlank() }
            ?: emptyList()
        if (rawPaths.isEmpty()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_source", "source_image_paths must contain at least one path"))
        }
        if (rawPaths.size > 16) {
            return@Tool fmTextPart(fmErrEnvelope("too_many_sources", "at most 16 source images are supported"))
        }
        val count = (obj["count"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(1, 4)
        val aspect = parseAspectRatio(obj["aspect_ratio"]?.jsonPrimitive?.contentOrNull)
            ?: return@Tool fmTextPart(fmErrEnvelope(
                "bad_aspect_ratio",
                "aspect_ratio must be one of: square, landscape, portrait",
            ))

        val expanded = mutableListOf<String>()
        for (rawPath in rawPaths) {
            val path = AgentWorkspace.expand(rawPath)
            PathSafetyGuard.check(path)?.let { v ->
                return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
            }
            val file = File(path)
            if (!file.exists() || !file.isFile) {
                return@Tool fmTextPart(fmErrEnvelope("not_found", "File not found: $rawPath"))
            }
            expanded.add(file.absolutePath)
        }

        // His daily cap (Settings -> Video generation) is checked and a slot reserved before anything is spent.
        val hold = mediaLedger?.hold(callerConversationId, "edit", count)
        if (hold is me.rerere.rikkahub.data.ai.media.MediaHold.Refused) {
            return@Tool fmTextPart(fmErrEnvelope("daily_cap_reached", hold.reason))
        }
        val paid = me.rerere.rikkahub.data.ai.media.PaidOutput()
        try {
            // A chosen service whose model takes source images edits there; any other keeps the chat model.
            videoGenRepository?.imageService()?.takeIf { it.editField() != null }?.let { service ->
                val images = videoGenRepository.editImages(service, prompt, shapeFor(aspect), count, expanded)
                return@Tool serviceImageParts(
                    service, images, prompt, GenMediaEntity.TYPE_IMAGE_EDIT, expanded.joinToString("\n"), "edit",
                    filesManager, genMediaRepository, callerConversationId,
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

            val params = ImageEditParams(
                model = model,
                prompt = prompt,
                images = expanded,
                numOfImages = count,
                aspectRatio = aspect,
                customHeaders = model.customHeaders,
                customBody = model.customBodies,
            )

            val parts = mutableListOf<UIMessagePart>()
            val savedPaths = mutableListOf<String>()
            providerManager.getProviderByType(provider).editImage(provider, params).collect { item ->
                if (!item.partial) {
                    val file = GeneratedMediaStore.saveImageToStorage(
                        filesManager = filesManager,
                        genMediaRepository = genMediaRepository,
                        item = item,
                        prompt = prompt,
                        modelName = model.displayName,
                        index = savedPaths.size,
                        type = GenMediaEntity.TYPE_IMAGE_EDIT,
                        sourcePaths = expanded.joinToString("\n"),
                    )
                    savedPaths.add(file.absolutePath)
                    parts.add(UIMessagePart.Image(url = "file://${file.absolutePath}"))
                }
            }
            if (parts.isEmpty()) {
                return@Tool fmTextPart(fmErrEnvelope("no_output", "The provider returned no final image."))
            }
            // Count the paid edit outputs.
            MediaSpendLedger.record(callerConversationId, "edit", savedPaths.size)
            paid.made(savedPaths.size, model.displayName)
            // Same readback as generate_image: the saved files are the
            // evidence, and a paid edit whose output never reached storage must not read as success.
            val verifiedCount = savedPaths.count { p ->
                val f = java.io.File(p)
                f.isFile && f.length() > 0
            }
            val editEffect = when {
                savedPaths.isEmpty() -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                verifiedCount == savedPaths.size -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                verifiedCount > 0 -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            }
            parts.add(UIMessagePart.Text(buildJsonObject {
                put("count", savedPaths.size)
                put("model", model.displayName)
                put("paths", savedPaths.joinToString(", "))
                put("files_verified", verifiedCount)
            }.withEffect(editEffect).toString()))
            parts
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fmTextPart(fmErrEnvelope("edit_failed", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(e.message)))
        } finally {
            // After the paid call: the reserved slot becomes what it made, or is given back.
            mediaLedger.settle(hold, paid)
        }
    },
)
