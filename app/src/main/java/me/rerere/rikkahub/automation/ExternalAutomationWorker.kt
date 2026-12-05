package me.rerere.rikkahub.automation

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.BackgroundRunForeground
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Runs another app's RUN_TASK as expedited WorkManager work, promoted to the foreground. It ran
 * detached on the app scope, so nothing kept the process alive: Android could end it mid-turn
 * and the calling app never heard how the task ended.
 */
class ExternalAutomationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params), KoinComponent {

    private val dispatcher: ExternalAutomationDispatcher by inject()

    private fun label(): String = applicationContext.getString(R.string.external_automation_run_label)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        BackgroundRunForeground.foregroundInfo(applicationContext, label(), id)

    override suspend fun doWork(): Result {
        val prompt = inputData.getString(KEY_PROMPT) ?: return Result.failure()
        BackgroundRunForeground.promote(applicationContext, this, label())
        dispatcher.runHeadless(
            prompt = prompt,
            requestId = inputData.getString(KEY_REQUEST_ID),
            returnAction = inputData.getString(KEY_RETURN_ACTION),
            returnPackage = inputData.getString(KEY_RETURN_PACKAGE),
        )
        return Result.success()
    }

    companion object {
        private const val KEY_PROMPT = "prompt"
        private const val KEY_REQUEST_ID = "request_id"
        private const val KEY_RETURN_ACTION = "return_action"
        private const val KEY_RETURN_PACKAGE = "return_package"

        /** WorkManager input is capped at 10 KB; a longer prompt keeps the in-process path. */
        internal const val MAX_PROMPT_CHARS = 3_000

        internal fun request(prompt: String, requestId: String?, returnAction: String?, returnPackage: String?): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<ExternalAutomationWorker>()
                .setInputData(
                    workDataOf(
                        KEY_PROMPT to prompt,
                        KEY_REQUEST_ID to requestId,
                        KEY_RETURN_ACTION to returnAction,
                        KEY_RETURN_PACKAGE to returnPackage,
                    ),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()

        fun enqueue(context: Context, prompt: String, requestId: String?, returnAction: String?, returnPackage: String?) {
            WorkManager.getInstance(context).enqueue(request(prompt, requestId, returnAction, returnPackage))
        }
    }
}
