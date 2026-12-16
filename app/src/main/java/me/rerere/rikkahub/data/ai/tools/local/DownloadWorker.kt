package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.net.MyServers
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.BackgroundRunForeground
import me.rerere.rikkahub.utils.NotificationIds
import me.rerere.rikkahub.utils.sendNotification
import okhttp3.OkHttpClient
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.net.InetAddress

/**
 * T3: download_file's download, in the background as DownloadManager's was, so the turn goes on:
 * expedited work promoted to the foreground, through the guarded client ([fetchToDownloads]) into
 * a temp file and then his Downloads. A notification says when it finished or why it failed. The
 * egress policy travels as his listed servers ([EgressPolicy.listed]: empty for a run he was not
 * present for, which is public-only).
 */
class DownloadWorker internal constructor(
    context: Context,
    params: WorkerParameters,
    /** What the download needs; null takes the app's own (tests pass theirs). */
    private val deps: Deps?,
) : CoroutineWorker(context, params), KoinComponent {

    constructor(context: Context, params: WorkerParameters) : this(context, params, null)

    internal class Deps(
        val client: OkHttpClient,
        val tempDir: File,
        val egressGuard: (OkHttpClient, EgressPolicy) -> OkHttpClient,
        val publish: (File, String, String?) -> SavedDownload,
        val resolve: (String) -> List<InetAddress>,
        val notify: (title: String, text: String) -> Unit,
        val maxBytes: Long = MAX_DOWNLOAD_BYTES,
        /** His My servers list now (Settings › Network): a server he removed since the call is not reached. */
        val currentMyServers: () -> List<String> = { emptyList() },
    )

    private fun appDeps(): Deps = Deps(
        client = get(),
        tempDir = File(applicationContext.cacheDir, "downloads"),
        egressGuard = DOWNLOAD_EGRESS_GUARD,
        publish = { file, name, mime -> publishToDownloads(applicationContext, file, name, mime) },
        resolve = { InetAddress.getAllByName(it).toList() },
        notify = { title, text ->
            applicationContext.sendNotification(CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID, NotificationIds.backgroundRun(id), tag = NOTICE_TAG) {
                this.title = title
                content = text
                autoCancel = true
            }
        },
        currentMyServers = { get<SettingsStore>().settingsFlow.value.networkSetting.myServers },
    )

    private fun label(name: String) = applicationContext.getString(R.string.download_file_running, name)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        BackgroundRunForeground.foregroundInfo(applicationContext, label(inputData.getString(KEY_NAME).orEmpty()), id)

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: return Result.failure()
        val name = inputData.getString(KEY_NAME) ?: downloadName(null)
        val d = deps ?: appDeps()
        sweepStaleParts(d.tempDir)
        // A download Android stopped and restarted (a process kill, a lost foreground) gets a few tries, not forever.
        val outcome = if (runAttemptCount >= MAX_ATTEMPTS) {
            downloadFailed(name, "stopped $runAttemptCount times before it finished")
        } else {
            if (deps == null) BackgroundRunForeground.promote(applicationContext, this, label(name))
            try {
                download(url, name, d)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "download of $name failed", e)
                downloadFailed(name, e.message ?: e::class.java.simpleName)
            }
        }
        val failed = outcome["error"] != null
        fun field(key: String) = outcome[key]?.jsonPrimitive?.contentOrNull
        if (failed) {
            d.notify(
                applicationContext.getString(R.string.download_file_failed_title),
                applicationContext.getString(R.string.download_file_failed_text, name, field("reason") ?: field("detail") ?: field("error")),
            )
        } else {
            d.notify(
                applicationContext.getString(R.string.download_file_done_title),
                applicationContext.getString(R.string.download_file_done_text, field("filename") ?: name),
            )
        }
        val output = workDataOf(KEY_OUTCOME to outcome.toString())
        return if (failed) Result.failure(output) else Result.success(output)
    }

    /**
     * The download itself. The servers the call could reach are those of his list then that are
     * still on it now; the link is checked again (a name can answer differently by now), then
     * every hop through the guarded client.
     */
    private suspend fun download(url: String, name: String, d: Deps): JsonObject {
        val queued = inputData.getStringArray(KEY_MY_SERVERS)?.toList().orEmpty()
        val now = MyServers.entries(d.currentMyServers()).map { it.text }.toSet()
        val listed = MyServers.entries(queued).map { it.text }.filter { it in now }
        val egress = EgressPolicy.myServers(MyServers.entries(listed), interactive = listed.isNotEmpty())
        return downloadTargetRefusal(url, egress, d.resolve)?.let { Json.parseToJsonElement(it) as JsonObject }
            ?: fetchToDownloads(url, name, egress, d.client, d.tempDir, d.egressGuard, d.publish, d.maxBytes)
    }

    /** Temp files an earlier run left (a process killed mid-download): older than any call can last. */
    private fun sweepStaleParts(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_PART_MS
        dir.listFiles { file -> file.name.startsWith("download-") && file.name.endsWith(".part") && file.lastModified() < cutoff }
            ?.forEach { if (!it.delete()) Log.w(TAG, "could not delete ${it.name}") }
    }

    companion object {
        internal const val KEY_URL = "url"
        internal const val KEY_NAME = "name"
        internal const val KEY_MY_SERVERS = "my_servers"
        internal const val KEY_OUTCOME = "outcome"
        private const val NOTICE_TAG = "download_file"
        private const val TAG = "DownloadWorker"
        private const val MAX_ATTEMPTS = 3
        private const val STALE_PART_MS = 60L * 60 * 1000

        internal fun request(url: String, name: String, myServers: List<String>): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_NAME to name, KEY_MY_SERVERS to myServers.toTypedArray()))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()

        /** Starts the download of [url] as [name]; returns the work's id. */
        fun enqueue(context: Context, url: String, name: String, myServers: List<String>): String {
            val request = request(url, name, myServers)
            WorkManager.getInstance(context).enqueue(request)
            return request.id.toString()
        }
    }
}
