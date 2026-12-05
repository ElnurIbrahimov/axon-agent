package me.rerere.rikkahub.workflow.execution

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Phase 3 - where a running fire stands, written after every finished step: the next step to
 * run and the data the earlier steps produced. [sideEffectAt] is set just before a step that
 * may change something starts; when it equals [nextIndex] the run died inside that step, so a
 * resume would risk doing it twice and the run is closed instead.
 */
@Serializable
data class RunCheckpoint(
    val runRowId: Long,
    val workflowId: String,
    val firedAtMs: Long,
    val ledgerId: String,
    val nextIndex: Int,
    val context: JsonObject,
    val sideEffectAt: Int? = null,
    /** [me.rerere.rikkahub.service.LiveWork.epoch] of the process that wrote it. */
    val epoch: String? = null,
)

/** True when the run can continue after a process loss without repeating a side effect. */
fun RunCheckpoint.isResumable(): Boolean = sideEffectAt == null || sideEffectAt < nextIndex

/** How long after its fire a run killed with the app may still pick up where it stopped. */
const val RESUME_MAX_AGE_MS = 10L * 60_000L

/**
 * True when the run fired too long ago to finish now: the sweep runs at the next app open,
 * possibly hours later, and a late text or alarm is worse than none.
 */
fun RunCheckpoint.tooLateToResume(nowMs: Long): Boolean = nowMs - firedAtMs > RESUME_MAX_AGE_MS

/** One small file per running fire under filesDir/workflow_checkpoints. */
object WorkflowCheckpoints {
    private const val TAG = "WorkflowCheckpoints"
    private val json = Json { ignoreUnknownKeys = true }

    private fun dir(context: Context) = File(context.filesDir, "workflow_checkpoints")

    fun write(context: Context, checkpoint: RunCheckpoint) {
        try {
            val dir = dir(context).apply { mkdirs() }
            val target = File(dir, "${checkpoint.runRowId}.json")
            val temp = File(dir, "${checkpoint.runRowId}.json.tmp")
            temp.writeText(json.encodeToString(RunCheckpoint.serializer(), checkpoint))
            if (!temp.renameTo(target)) {
                target.delete()
                temp.renameTo(target)
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "checkpoint write failed for run ${checkpoint.runRowId}", e)
        }
    }

    fun clear(context: Context, runRowId: Long) {
        File(dir(context), "$runRowId.json").delete()
    }

    fun all(context: Context): List<RunCheckpoint> =
        dir(context).listFiles { file -> file.name.endsWith(".json") }.orEmpty().mapNotNull { file ->
            try {
                json.decodeFromString(RunCheckpoint.serializer(), file.readText())
            } catch (e: Exception) {
                Log.w(TAG, "dropping unreadable checkpoint ${file.name}", e)
                file.delete()
                null
            }
        }
}
