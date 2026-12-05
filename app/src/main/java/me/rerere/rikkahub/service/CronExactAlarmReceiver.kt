package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Fires the natural cron run when a one-shot job's exact alarm
 * goes off. The WorkManager request stays armed as an inexact fallback; the worker's replay
 * guard suppresses a duplicate slot if both arrive.
 */
class CronExactAlarmReceiver : BroadcastReceiver(), KoinComponent {

    private val scheduler: CronJobScheduler by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_COMMITMENT_DUE) {
            // A dated to-do's own alarm (T2): ring it if it is still open and still due now.
            val commitmentId = ExactAlarmScheduler.commitmentIdFrom(intent) ?: return
            val pending = goAsync()
            scope.launch {
                try {
                    CommitmentDueRinger.ring(context.applicationContext, commitmentId)
                } catch (t: Throwable) {
                    Log.w(TAG, "due alarm failed for commitment $commitmentId", t)
                } finally {
                    pending.finish()
                }
            }
            return
        }
        if (intent.action == ACTION_WORKFLOW_ALARM) {
            // A slot that already fired (the inexact request came first) is stale: ignore it.
            val workflowId = ExactAlarmScheduler.armedWorkflowFor(context, intent) ?: return
            val pending = goAsync()
            scope.launch {
                try {
                    me.rerere.rikkahub.workflow.trigger.TimeCronTriggerFamily.fireNow(context, workflowId)
                } catch (t: Throwable) {
                    Log.w(TAG, "exact alarm dispatch failed for workflow $workflowId", t)
                } finally {
                    pending.finish()
                }
            }
            return
        }
        if (intent.action != ACTION_EXACT_ALARM) return
        val jobId = ExactAlarmScheduler.jobIdFrom(intent)
        if (jobId.isNullOrBlank()) {
            Log.w(TAG, "exact alarm without a job id")
            return
        }
        // goAsync + a short worker enqueue: the exact alarm is only the wake-up signal. The
        // running-fire check reads WorkManager's database, so it runs off the main thread.
        val pending = goAsync()
        scope.launch {
            try {
                scheduler.triggerNaturalFireNow(jobId)
            } catch (t: Throwable) {
                Log.w(TAG, "exact alarm dispatch failed for $jobId", t)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "CronExactAlarm"
        const val ACTION_EXACT_ALARM = "me.rerere.rikkahub.action.CRON_EXACT_ALARM"
        const val ACTION_WORKFLOW_ALARM = "me.rerere.rikkahub.action.WORKFLOW_EXACT_ALARM"
        const val ACTION_COMMITMENT_DUE = "me.rerere.rikkahub.action.COMMITMENT_DUE_ALARM"
    }
}
