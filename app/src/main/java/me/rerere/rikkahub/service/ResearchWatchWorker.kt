package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.net.ReaderAgent
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.reportChanged
import me.rerere.rikkahub.data.ai.tools.runPersistedResearch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.utils.sendNotification
import okhttp3.OkHttpClient
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "ResearchWatch"

/** Phase 5 - deep-link extra: open Research history. */
internal const val EXTRA_OPEN_RESEARCH = "openResearch"

/**
 * Whether a watched question's re-run tells the owner: only a finished run whose report found
 * something new (or had nothing to compare with). A run cut short has no "what changed" section,
 * and it used to notify as if something had changed.
 */
internal fun watchShouldNotify(result: ResearchResult): Boolean =
    result.status == ResearchResult.STATUS_SUCCEEDED && reportChanged(result.reportMd) != false

/**
 * Phase 5 - living reports: a question the owner chose to watch is researched again every week.
 * The run starts from the previous report (research memory) and says what changed; the owner is
 * told only when something material did. A fixed, owner-chosen question run by the research
 * engine itself - no model picks tools here, so the unattended-tool rule is untouched.
 */
object ResearchWatches {
    /** Where an older install kept the watched questions; read once by [syncAtLaunch]. */
    private const val LEGACY_PREFS = "research_watches"
    internal const val EVERY_DAYS = 7L
    internal const val WORK_TAG = "research_watch"
    private const val ID_TAG_PREFIX = "research_watch_id:"

    private fun legacyPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)

    fun idOf(question: String): String = Integer.toHexString(question.trim().lowercase().hashCode())

    fun isWatched(settings: Settings, question: String): Boolean =
        settings.researchWatches.any { idOf(it) == idOf(question) }

    fun question(settings: Settings, id: String): String? = settings.researchWatches.firstOrNull { idOf(it) == id }

    suspend fun watch(context: Context, store: SettingsStore, question: String) {
        val trimmed = question.trim()
        store.update { s -> s.copy(researchWatches = s.researchWatches.filterNot { idOf(it) == idOf(trimmed) } + trimmed) }
        schedule(context, trimmed)
    }

    suspend fun unwatch(context: Context, store: SettingsStore, question: String) {
        store.update { s -> s.copy(researchWatches = s.researchWatches.filterNot { idOf(it) == idOf(question) }) }
        WorkManager.getInstance(context).cancelUniqueWork(workName(idOf(question)))
    }

    /**
     * Called at every launch. The watched questions used to live in a preferences file and in
     * WorkManager's database, which no backup carries, so a restore ended every living report.
     * They are in the settings now: an older install's list moves in once, then WorkManager is made
     * to match the settings exactly (a restored backup gets its watches back; a dropped one stops).
     */
    suspend fun syncAtLaunch(context: Context, store: SettingsStore) {
        val settings = store.settingsFlowRaw.first().takeUnless { it.init } ?: return
        val legacy = legacyPrefs(context).all.values.filterIsInstance<String>()
        val watches = if (legacy.isEmpty()) {
            settings.researchWatches
        } else {
            val merged = (settings.researchWatches + legacy.map { it.trim() }).distinctBy(::idOf)
            store.update { it.copy(researchWatches = merged) }
            legacyPrefs(context).edit(commit = true) { clear() }
            merged
        }
        rescheduleAll(context, watches)
    }

    private fun rescheduleAll(context: Context, watches: List<String>) {
        val workManager = WorkManager.getInstance(context)
        watches.forEach { schedule(context, it) }
        val keep = watches.map(::idOf).toSet()
        runCatching { workManager.getWorkInfosByTag(WORK_TAG).get() }
            .onFailure { Log.w(TAG, "could not list scheduled watches", it) }
            .getOrDefault(emptyList())
            .filterNot { it.state.isFinished }
            .forEach { info ->
                val id = info.tags.firstOrNull { it.startsWith(ID_TAG_PREFIX) }?.removePrefix(ID_TAG_PREFIX)
                if (id != null && id !in keep) workManager.cancelWorkById(info.id)
            }
    }

    private fun schedule(context: Context, question: String) {
        val id = idOf(question)
        val request = PeriodicWorkRequestBuilder<ResearchWatchWorker>(EVERY_DAYS, TimeUnit.DAYS)
            .setInitialDelay(EVERY_DAYS, TimeUnit.DAYS)
            .setInputData(workDataOf(ResearchWatchWorker.KEY_ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build())
            .addTag(WORK_TAG)
            .addTag(ID_TAG_PREFIX + id)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(workName(id), ExistingPeriodicWorkPolicy.KEEP, request)
    }

    private fun workName(id: String) = "research_watch_$id"
}

class ResearchWatchWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {
    private val settingsStore: SettingsStore by inject()
    private val dao: ResearchRunDao by inject()
    private val runRepository: AgentRunRepository by inject()
    private val providerManager: ProviderManager by inject()
    private val okHttpClient: OkHttpClient by inject()

    override suspend fun doWork(): Result {
        bootRestoreGate.await()
        val id = inputData.getString(KEY_ID) ?: return Result.success()
        val settings = loadedResearchSettings(settingsStore) ?: return Result.retry()
        if (automationsPaused(settings)) return Result.success()
        val question = ResearchWatches.question(settings, id) ?: return Result.success()
        val request = ResearchRequest(
            runUid = Uuid.random().toString(),
            question = question,
            maxSources = 10,
            deep = false,
            startedAt = System.currentTimeMillis(),
        )
        val engine = DeepResearchEngine.real(
            providerManager = providerManager,
            httpClient = okHttpClient,
            tempDir = applicationContext.cacheDir,
            readerUserAgent = { ReaderAgent.resolve(settings.networkSetting.userAgent) },
        )
        val result = try {
            runPersistedResearch(
                engine = engine,
                dao = dao,
                runRepository = runRepository,
                settings = settings,
                request = request,
                renderReader = null,
                fetchEnabled = settings.enableWebFetchTools,
                liveProgress = false,
                // The re-run looks for what is new since the last report, not the whole topic again.
                windowSincePrior = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable, as ResearchWorker does: an Error (a regex that fails at class load on
            // Android's ICU engine, an OOM on a huge page) used to escape the worker.
            Log.w(TAG, "watch run failed", e)
            return Result.success()
        }
        if (watchShouldNotify(result)) {
            applicationContext.sendNotification(CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID, ResearchWork.notificationId(request.runUid)) {
                title = applicationContext.getString(R.string.research_watch_changed_title)
                content = question.take(160)
                autoCancel = true
                contentIntent = android.app.PendingIntent.getActivity(
                    applicationContext,
                    id.hashCode(),
                    android.content.Intent(applicationContext, me.rerere.rikkahub.RouteActivity::class.java).apply {
                        flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_OPEN_RESEARCH, true)
                    },
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }
        return Result.success()
    }

    companion object {
        internal const val KEY_ID = "watch_id"
    }
}
