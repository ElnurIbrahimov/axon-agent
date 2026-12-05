package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.videogen.VideoGenRepository

/**
 * `video_generation_status` - list recent video generation tasks (or one by id). Read-only;
 * no approval needed. The rows mirror what the poll worker is doing.
 */
fun videoGenerationStatusTool(repository: VideoGenRepository): Tool = Tool(
    name = "video_generation_status",
    parallelSafe = true,
    description = "Check video generation tasks: status (pending/running/succeeded/failed), " +
        "the saved file path when ready, or the error when failed. Optionally pass task_id " +
        "to check a specific task; otherwise the most recent tasks are listed.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional task id returned by generate_video")
                })
            },
        )
    },
    execute = { input ->
        val id = input.jsonObject["task_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val rows = if (id != null) listOfNotNull(repository.get(id)) else repository.recent(10)
        val array = buildJsonArray {
            rows.forEach { row -> add(row.toStatusJson()) }
        }
        fmTextPart(array.toString())
    },
)

internal fun VideoGenTaskEntity.toStatusJson() = buildJsonObject {
    put("task_id", id)
    put("status", status)
    put("provider", provider)
    put("prompt", prompt.take(120))
    localPath?.let { put("local_path", it) }
    outputUrl?.let { put("output_url", it) }
    error?.let { put("error", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(it, max = 240)) }
    put("updated_at", updatedAt)
}
