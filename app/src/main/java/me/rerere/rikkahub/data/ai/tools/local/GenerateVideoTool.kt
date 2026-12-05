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
import me.rerere.rikkahub.data.ai.media.MediaSpendLedger
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.videogen.VideoGenRepository

/**
 * `generate_video` - submit a text-to-video task to the configured provider. The provider
 * works asynchronously (task duration is minutes), so this returns immediately with a task
 * id; the finished video arrives as a notification, lands in filesDir/videos and shows in
 * the media gallery. Progress via video_generation_status.
 *
 * Approval-gated by name (ToolApprovalDefaults.ALWAYS_ASK): each call spends money on a
 * remote provider and posts the prompt to it.
 */
fun generateVideoTool(
    repository: VideoGenRepository,
    callerConversationId: String? = null,
    mediaLedger: me.rerere.rikkahub.data.ai.media.MediaLedger? = null,
): Tool = Tool(
    name = "generate_video",
    description = "Generate a video from a text prompt using the user's configured video provider. " +
        "Returns immediately with a task id - generation takes minutes in the background. " +
        "The finished video is announced with a notification, saved to the media gallery and posted in this chat. " +
        "Use video_generation_status to check progress. " +
        "Takes a text prompt, and optionally image_path: a photo to animate, which becomes the video's first frame " +
        "(Aliyun, MiniMax, Volcengine, Runway and fal image-to-video models take one; Luma can't).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("prompt", buildJsonObject {
                    put("type", "string")
                    put("description", "What the video should show. Describe subject, action, camera and style.")
                })
                put("duration_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Desired duration in seconds. Provider defaults apply when omitted.")
                })
                put("aspect_ratio", buildJsonObject {
                    put("type", "string")
                    put("description", "e.g. 16:9, 9:16, 1:1. Provider defaults apply when omitted.")
                })
                put("resolution", buildJsonObject {
                    put("type", "string")
                    put("description", "e.g. 720p, 1080p. Provider defaults apply when omitted.")
                })
                put("image_path", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional photo to animate: an absolute path or ~/... (JPEG, PNG or WebP, at most 10 MB). It becomes the first frame.")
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
        val duration = obj["duration_seconds"]?.jsonPrimitive?.intOrNull
        val aspectRatio = obj["aspect_ratio"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val resolution = obj["resolution"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        // "Animate this photo": checked like every other file a tool reads, and sent only once it passes.
        val imagePath = obj["image_path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { raw ->
            val path = AgentWorkspace.expand(raw)
            PathSafetyGuard.check(path)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
            val file = java.io.File(path)
            if (!file.isFile) return@Tool fmTextPart(fmErrEnvelope("not_found", "Photo not found: $raw"))
            if (file.extension.lowercase() !in ANIMATE_PHOTO_EXTENSIONS) {
                return@Tool fmTextPart(fmErrEnvelope("unsupported_photo", "Video services take a JPEG, PNG or WebP photo, not .${file.extension}."))
            }
            if (file.length() > MAX_ANIMATE_PHOTO_BYTES) {
                return@Tool fmTextPart(fmErrEnvelope(
                    "photo_too_large",
                    "The photo is ${file.length() / (1024 * 1024)} MB; video services take at most ${MAX_ANIMATE_PHOTO_BYTES / (1024 * 1024)} MB. Use a smaller photo.",
                ))
            }
            file.absolutePath
        }

        // His daily cap (Settings -> Video generation) is checked and a slot reserved before anything is spent.
        val hold = mediaLedger?.hold(callerConversationId, "video", 1)
        if (hold is me.rerere.rikkahub.data.ai.media.MediaHold.Refused) {
            return@Tool fmTextPart(fmErrEnvelope("daily_cap_reached", hold.reason))
        }
        val paid = me.rerere.rikkahub.data.ai.media.PaidOutput()
        try {
            repository.submit(
                prompt = prompt,
                durationSeconds = duration,
                aspectRatio = aspectRatio,
                resolution = resolution,
                // Trace the video back to the chat that requested it (the
                // parameter existed; every caller left it null, so the task row's
                // conversationId was dead).
                conversationId = callerConversationId,
                imagePath = imagePath,
            ).fold(
                onSuccess = { row ->
                    // Count the submitted paid video task.
                    MediaSpendLedger.record(callerConversationId, "video")
                    paid.made(1, row.provider)
                    fmTextPart(buildJsonObject {
                        put("task_id", row.id)
                        put("provider", row.provider)
                        put("note", "Generation runs in the background - you will get a notification when the video is ready and it will be in the media gallery.")
                    // Video generation is asynchronous: this call only SUBMITS a
                    // task. The effect (a finished video) happens later, so the honest verdict is
                    // DISPATCHED. The old `success: true` read as if the video were ready.
                    }.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString())
                },
                onFailure = { e ->
                    fmTextPart(fmErrEnvelope("submit_failed", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(e.message)))
                },
            )
        } finally {
            // After the submit: the reserved slot stays for a task that started, else it is given back.
            mediaLedger.settle(hold, paid)
        }
    },
)

/** The largest photo generate_video sends to animate (vendors take 20-30 MB; Runway 5 MB as sent). */
internal const val MAX_ANIMATE_PHOTO_BYTES = 10L * 1024 * 1024

private val ANIMATE_PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
