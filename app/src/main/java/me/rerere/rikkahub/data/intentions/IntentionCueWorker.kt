package me.rerere.rikkahub.data.intentions

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.bootRestoreGate
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "IntentionCueWorker"

/**
 * One-shot work for intentions; no periodic worker.
 * - Wi-Fi + charging: the OS starts it once the phone charges on an unmetered network, and it
 *   fires the cue. At night, during a "not now" pause or while he still has it in mind, it waits
 *   again (same constraints) until that is over.
 * - A reminder that matched at night is posted at 08:00.
 */
class IntentionCueWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val firer: IntentionFirer by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wake must not race a staged restore install.
        bootRestoreGate.await()
        val commitmentId = inputData.getString(KEY_COMMITMENT_ID) ?: return Result.success()
        return try {
            when (inputData.getString(KEY_MODE)) {
                MODE_WIFI -> {
                    val now = System.currentTimeMillis()
                    val outcome = firer.onMatch(commitmentId, CueMatch.WifiCharging(now), holdAtNight = true)
                    if (outcome is FireOutcome.Held) {
                        // Chained after this run, so the wait starts once it ends (REPLACE would stop it).
                        enqueueWifi(applicationContext, commitmentId, outcome.untilMs - now, ExistingWorkPolicy.APPEND_OR_REPLACE)
                    }
                }
                MODE_POST -> firer.postDeferred(commitmentId)
                else -> Log.w(TAG, "unknown mode for $commitmentId")
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "intention work failed for $commitmentId", e)
            Result.retry()
        }
    }

    companion object {
        internal const val KEY_COMMITMENT_ID = "commitment_id"
        internal const val KEY_MODE = "mode"
        internal const val MODE_WIFI = "wifi_charging"
        internal const val MODE_POST = "post"

        fun wifiWorkName(commitmentId: String) = "intention_wifi_$commitmentId"
        fun postWorkName(commitmentId: String) = "intention_post_$commitmentId"

        /** Starts once the phone charges on Wi-Fi (an unmetered network), not before [delayMs]. */
        fun enqueueWifi(
            context: Context,
            commitmentId: String,
            delayMs: Long,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
        ) {
            val request = OneTimeWorkRequestBuilder<IntentionCueWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresCharging(true)
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .build(),
                )
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_COMMITMENT_ID to commitmentId, KEY_MODE to MODE_WIFI))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(wifiWorkName(commitmentId), policy, request)
        }

        fun cancelWifi(context: Context, commitmentId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(wifiWorkName(commitmentId))
        }

        /** Posts the reminder for a cue that fired at night, at [delayMs] from now. */
        fun enqueuePost(context: Context, commitmentId: String, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<IntentionCueWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_COMMITMENT_ID to commitmentId, KEY_MODE to MODE_POST))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(postWorkName(commitmentId), ExistingWorkPolicy.REPLACE, request)
        }
    }
}
