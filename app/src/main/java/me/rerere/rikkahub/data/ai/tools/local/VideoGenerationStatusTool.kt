package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.videogen.VideoGenRepository
import me.rerere.rikkahub.videogen.isGivenUp
import me.rerere.rikkahub.videogen.isMadeButNotSaved
import me.rerere.rikkahub.videogen.saveProblem

/**
 * `video_generation_status` - list recent video generation tasks (or one by id). Read-only;
 * no approval needed. The rows mirror what the poll worker is doing. With check_again the app asks
 * the provider once more about a job it gave up; asking costs nothing and makes no new video.
 */
fun videoGenerationStatusTool(repository: VideoGenRepository): Tool = Tool(
    name = "video_generation_status",
    parallelSafe = true,
    description = "Check video generation tasks: status (pending/running/succeeded/failed), " +
        "the saved file path when ready, or the error when failed. \"$NOT_SAVED_YET\" means the video exists: " +
        "give the user its output_url, which opens it now. Optionally pass task_id " +
        "to check a specific task; otherwise the most recent tasks are listed. " +
        "A task with can_check_again was given up without an answer from the provider: pass its task_id " +
        "with check_again true to ask the provider again (no cost, no new video).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional task id returned by generate_video")
                })
                put("check_again", buildJsonObject {
                    put("type", "boolean")
                    put("description", "With task_id: ask the provider again about a task marked can_check_again")
                })
            },
        )
    },
    execute = { input ->
        val id = input.jsonObject["task_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (input.jsonObject["check_again"]?.jsonPrimitive?.booleanOrNull == true) {
            if (id == null) return@Tool fmTextPart(fmErrEnvelope("missing_task_id", "check_again needs the task_id of the video to ask about."))
            if (!repository.checkAgain(id)) {
                val row = repository.get(id) ?: return@Tool fmTextPart(fmErrEnvelope("not_found", "No video task with id $id."))
                return@Tool fmTextPart(fmErrEnvelope("nothing_to_check", nothingToCheck(row)))
            }
        }
        val rows = if (id != null) listOfNotNull(repository.get(id)) else repository.recent(10)
        val array = buildJsonArray {
            rows.forEach { row -> add(row.toStatusJson()) }
        }
        fmTextPart(array.toString())
    },
)

/** The status of a video that was made but is not on the phone, whether the app still tries or gave up. */
private const val NOT_SAVED_YET = "finished at the provider, not saved yet"

/** Why "check again" does not apply to [row]. */
private fun nothingToCheck(row: VideoGenTaskEntity): String = when (row.status) {
    VideoGenTaskEntity.STATUS_SUCCEEDED -> "This video is finished and saved."
    VideoGenTaskEntity.STATUS_FAILED -> "This task ended with the error shown, not for want of an answer, so there is nothing to ask again. " +
        "If a video was made after all, it is in the user's account at the provider."
    else -> if (row.isMadeButNotSaved) {
        "The provider has finished this video and the app keeps trying to save it. Its output_url opens it now."
    } else {
        "This task is still open; the app keeps asking the provider about it."
    }
}

internal fun VideoGenTaskEntity.toStatusJson() = buildJsonObject {
    put("task_id", id)
    put("status", if (isMadeButNotSaved) NOT_SAVED_YET else status)
    put("provider", provider)
    put("prompt", prompt.take(120))
    localPath?.let { put("local_path", it) }
    outputUrl?.let { put("output_url", it) }
    saveProblem?.let { put("not_saved_because", it) }
    // "No finished video" would be wrong for one that is made; an open job's reasons are said above.
    error?.takeIf { saveProblem == null && !(isMadeButNotSaved && isGivenUp) }?.let { put("error", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(it, max = 240)) }
    if (isGivenUp) put("can_check_again", true)
    put("updated_at", updatedAt)
}
