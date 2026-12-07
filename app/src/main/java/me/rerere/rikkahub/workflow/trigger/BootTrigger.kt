package me.rerere.rikkahub.workflow.trigger

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.koin.java.KoinJavaComponent

/**
 * Phase 12 — boot-completed family. The actual receiver is the existing
 * [me.rerere.rikkahub.service.CronBootReceiver] in the manifest, which already handles
 * BOOT_COMPLETED and MY_PACKAGE_REPLACED (not QUICKBOOT_POWERON: it
 * is not a protected broadcast and cannot be attributed). It calls
 * [WorkflowBootDispatcher.onBoot], which reads the boot workflows itself.
 *
 * Like [ManualTriggerFamily], this family only declares ownership of
 * [TriggerSpec.BootCompleted] so [TriggerRegistry] does not treat it as unhandled. Nothing to
 * register or unregister.
 */
internal class BootTriggerFamily : WorkflowTriggerFamily {
    override val name = "boot"
    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.BootCompleted
    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) = Unit
    override suspend fun shutdown() = Unit
}

/**
 * Bridge from the existing CronBootReceiver to the boot workflows. No second manifest
 * receiver. It reads the enabled workflows straight from the repository, so a boot never
 * depends on the trigger registry having started first (it used to hand the boot to the
 * registry's family, and did nothing, without a word in the log, when that was not bound yet).
 */
object WorkflowBootDispatcher {
    private const val TAG = "WorkflowTrigger"

    /** Called by the boot receiver on BOOT_COMPLETED: fires the boot workflows on the app scope. */
    fun onBoot() {
        val scope = try {
            KoinJavaComponent.getKoin().get<AppScope>()
        } catch (failure: Exception) {
            Log.w(TAG, "boot: app scope unavailable; boot workflows not fired", failure)
            return
        }
        scope.launch(Dispatchers.IO) { fireBootWorkflows() }
    }

    /**
     * Fires every enabled BootCompleted workflow through the engine callback (which re-checks
     * enabled, pause, quiet hours, cooldown and conditions). One failing workflow does not stop
     * the others.
     */
    internal suspend fun fireBootWorkflows() {
        val (fire, defs) = BootTriggerHelper.repositoryLookup() ?: return
        for (wf in defs) {
            if (wf.trigger !is TriggerSpec.BootCompleted) continue
            try {
                fire.onFire(wf.id, wf.trigger)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "boot fire failed for wf=${wf.id}", failure)
            }
        }
    }
}

/**
 * Mirrors [me.rerere.rikkahub.workflow.trigger.TimeCronWorkerHelper]: resolves the repository
 * and the engine callback via Koin. Returns the engine fire callback plus the currently-enabled
 * workflow definitions (the dispatcher filters to BootCompleted). Null, logged, when Koin is not
 * ready or the read fails.
 */
internal object BootTriggerHelper {
    private const val TAG = "WorkflowTrigger"

    suspend fun repositoryLookup(): Pair<TriggerFireCallback, List<WorkflowDefinition>>? = try {
        val repo = KoinJavaComponent.getKoin().get<WorkflowRepository>()
        val engine = KoinJavaComponent.getKoin().get<WorkflowEngine>()
        engine.triggerCallback to repo.listEnabled().map { it.definition }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "boot: could not read the workflows; boot workflows not fired", failure)
        null
    }
}
