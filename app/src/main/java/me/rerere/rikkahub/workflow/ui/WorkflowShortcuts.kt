package me.rerere.rikkahub.workflow.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import org.koin.android.ext.android.inject

/**
 * P9e - a saved workflow on the home screen: one tap runs it, with no chat in between. The shortcut
 * opens [WorkflowShortcutActivity], which is not exported: only the system, starting the shortcut
 * Axon pinned, can open it, never another app.
 */
object WorkflowShortcuts {
    const val EXTRA_WORKFLOW_ID = "workflow_id"
    private const val ID_PREFIX = "workflow-"

    internal fun shortcutId(workflowId: String): String = ID_PREFIX + workflowId

    fun supported(context: Context): Boolean = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** Asks the launcher to pin [name] (the launcher shows its own confirmation); false when it cannot. */
    fun pin(context: Context, workflowId: String, name: String): Boolean {
        if (!supported(context)) return false
        val intent = Intent(context, WorkflowShortcutActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(EXTRA_WORKFLOW_ID, workflowId)
        val info = ShortcutInfoCompat.Builder(context, shortcutId(workflowId))
            .setShortLabel(name.take(SHORT_LABEL_MAX).ifBlank { context.getString(R.string.workflow_shortcut_default) })
            .setLongLabel(name.take(LONG_LABEL_MAX).ifBlank { context.getString(R.string.workflow_shortcut_default) })
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, info, null) }
            .onFailure { Log.w("WorkflowShortcuts", "pin failed for $workflowId", it) }
            .getOrDefault(false)
    }

    private const val SHORT_LABEL_MAX = 24
    private const val LONG_LABEL_MAX = 60
}

/** Runs the pinned workflow and closes at once; the run's result arrives as its usual notice. */
class WorkflowShortcutActivity : ComponentActivity() {
    private val engine: WorkflowEngine by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.getStringExtra(WorkflowShortcuts.EXTRA_WORKFLOW_ID)?.takeIf { it.isNotBlank() }
        if (id == null) {
            finish()
            return
        }
        Toast.makeText(this, R.string.workflow_shortcut_running, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        // The run outlives this activity: it closes at once and the run goes on.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val outcome = runCatching { engine.fire(id, manual = true) }
                .onFailure { Log.w("WorkflowShortcut", "run from the home screen failed for $id", it) }
                .getOrNull()
            // "Running" was already shown: a run a gate held back says so and why.
            val reason = outcome?.let { skipReason(it.status) } ?: return@launch
            withContext(Dispatchers.Main) {
                Toast.makeText(app, app.getString(R.string.workflow_shortcut_not_run, app.getString(reason)), Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }
}

/** Why a SKIPPED run did not run, as a string resource; null when it was not skipped. */
internal fun skipReason(status: WorkflowRunStatus): Int? = when (status) {
    WorkflowRunStatus.SKIPPED_PAUSED -> R.string.workflow_skip_paused
    WorkflowRunStatus.SKIPPED_DISABLED -> R.string.workflow_skip_disabled
    WorkflowRunStatus.SKIPPED_COOLDOWN -> R.string.workflow_skip_cooldown
    WorkflowRunStatus.SKIPPED_DAILY_CAP -> R.string.workflow_skip_daily_cap
    WorkflowRunStatus.SKIPPED_CONDITIONS -> R.string.workflow_skip_conditions
    else -> null
}
