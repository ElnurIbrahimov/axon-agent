package me.rerere.rikkahub.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Manifest-registered receiver for ADB-shell callers (`adb shell am broadcast …`).
 *
 * Why a separate receiver in addition to the activity: Android 14+ blocks a manifest
 * broadcast receiver from launching an activity in the background (target SDK 34+ enforces
 * this). The activity path is preferred for app-callers; the receiver path is preserved
 * specifically for ADB workflows where there's no caller-package gating to lean on (ADB
 * shell calls have empty `callingPackage`) — those are denied unless the master toggle is
 * on AND the broadcast carries the owner's `token` extra
 * (`adb shell am broadcast -n <pkg>/.automation.ExternalAutomationReceiver -a me.rerere.rikkahub.RUN_TASK --es task "…" --es token "…"`).
 */
class ExternalAutomationReceiver : BroadcastReceiver(), KoinComponent {

    private val config: ExternalAutomationConfig by inject()
    private val dispatcher: ExternalAutomationDispatcher by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                handle(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "receiver dispatch failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handle(intent: Intent) {
        val action = intent.action
        val requestId = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_REQUEST_ID)
        val returnAction = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_ACTION)
        val returnPackage = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_PACKAGE)
        val presentedToken = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_TOKEN)
        // Broadcast-receiver path lacks callingPackage. Use the established `<adb>` label
        // for logs; the label itself can never be trusted (addTrustedPackage enforces
        // package-identifier format), so only the token lets a broadcast run.
        val callerLabel = "<adb>"

        when (val classification = dispatcher.classifyCaller(callerLabel, presentedToken)) {
            is ExternalAutomationDispatcher.TrustResult.Disabled -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "feature_disabled")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.PendingUserApproval -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "untrusted_caller")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.Trusted -> { /* proceed */ }
        }

        when (action) {
            ExternalAutomationDispatcher.ACTION_RUN_TASK -> {
                val prompt = ExternalAutomationDispatcher.extractPrompt(
                    intent,
                    ExternalAutomationDispatcher.EXTRA_TASK,
                    ExternalAutomationDispatcher.EXTRA_TASK_B64,
                )
                if (prompt.isNullOrBlank()) {
                    dispatcher.rejectAndCallback(callerLabel, action, requestId, returnAction, returnPackage, "missing_prompt", callerTrusted = true)
                    return
                }
                dispatcher.dispatchTask(prompt, callerLabel, requestId, returnAction, returnPackage)
            }
            ExternalAutomationDispatcher.ACTION_RUN_JOB -> {
                val jobId = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_JOB_ID)
                dispatcher.dispatchJob(jobId, presentedToken, callerLabel, requestId, returnAction, returnPackage)
            }
            else -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "unsupported_action_for_broadcast", callerTrusted = true)
            }
        }
    }

    companion object {
        private const val TAG = "ExtAutomationRecv"
    }
}
