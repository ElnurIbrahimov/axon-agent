package me.rerere.rikkahub

import me.rerere.rikkahub.workflow.execution.isResumable
import me.rerere.rikkahub.workflow.execution.tooLateToResume
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import android.widget.Toast
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.runtime.Composer
import androidx.compose.runtime.tooling.ComposeStackTraceMode
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.ai.metadata.ModelMetadataStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.withAutoCompactionOnce
import me.rerere.rikkahub.data.datastore.withAutoSnapshotOnce
import me.rerere.rikkahub.data.datastore.withClaySwitch
import me.rerere.rikkahub.data.datastore.withLeanContext
import me.rerere.rikkahub.data.datastore.withoutLegacyUpstreamProvider
import me.rerere.rikkahub.data.datastore.withTidyProviders
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.data.sync.RestoreNotAppliedException
import me.rerere.rikkahub.data.sync.pruneStaleTempArchives
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.data.db.fts.FtsSyncGuard
import me.rerere.rikkahub.data.ai.memory.MessageEmbeddingService
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.WEB_CONFIRMATION_CHANNEL_ID
import me.rerere.workspace.WorkspaceManager
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin

private const val TAG = "AxonApp"

/**
 * Completed once the staged-restore pass has finished (success or failure);
 * boot steps that touch files a restore may replace await this instead of running under a
 * main-thread runBlocking.
 */
internal val bootRestoreGate = kotlinx.coroutines.CompletableDeferred<Unit>()

/**
 * The launch's staged-restore pass: installs it ([restore]) and tells him how it went in his own
 * language (a string resource, never a hard-coded message). Whatever it came to (installed, none
 * staged, dropped as stale, refused or rolled back), [keepPreUpgradeCopy] runs before this returns,
 * so the caller opens [bootRestoreGate] only after Room's older database has a restorable copy.
 */
internal suspend fun applyStagedRestoreAtLaunch(
    restore: suspend () -> Boolean,
    toastOnMain: (Int) -> Unit,
    keepPreUpgradeCopy: () -> Unit,
) {
    try {
        if (restore()) toastOnMain(R.string.backup_page_restore_success)
    } catch (e: me.rerere.rikkahub.data.sync.RestoreDroppedException) {
        Log.e(TAG, "A staged restore older than a day was dropped", e)
        toastOnMain(R.string.backup_restore_dropped_stale)
    } catch (e: RestoreNotAppliedException) {
        // Refused before anything was installed: still staged, the next launch tries again.
        Log.e(TAG, "Backup restore not applied; still staged", e)
        toastOnMain(R.string.backup_restore_not_applied)
    } catch (e: RestoreFailedException) {
        Log.e(TAG, "Backup restore rolled back", e)
        toastOnMain(R.string.backup_restore_rolled_back)
    } catch (e: Exception) {
        // Nothing about a bad staged restore may take down the launch
        // before the UI (and Koin) exist; degrade to the same recovery message.
        Log.e(TAG, "Backup restore failed unexpectedly", e)
        toastOnMain(R.string.backup_restore_rolled_back)
    } finally {
        // Before Room upgrades an older database (every DB user waits on the gate, so the file is
        // closed): keep a restorable copy of it, whatever the restore came to.
        runCatching { keepPreUpgradeCopy() }
            .onFailure { Log.w(TAG, "pre-upgrade database copy failed", it) }
    }
}

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"
const val SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID = "screen_recorder"

/** Interrupted background runs are kept (TTL 7 days), not deleted. */
internal const val INTERRUPTED_TITLE_PREFIX = "[Interrupted]"
private const val INTERRUPTED_NOTIFICATION_ID = 2005
private const val INTERRUPTED_NOTIFICATION_REQUEST = 410_701

class AxonApp : Application() {
    private fun toastOnMain(resId: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(this, resId, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The staged restore used to runBlocking the MAIN thread, even though
        // the common case is a cheap "nothing staged" check; the cache walk below ran under
        // it too. The restore now runs on a boot scope and the file-touching boot steps that
        // must not race it (tmp sweep, orphan sweep, DB maintenance) AWAIT an explicit gate.
        // Quick, idempotent inits elsewhere in onCreate stay synchronous as before.
        val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        bootScope.launch {
            try {
                applyStagedRestoreAtLaunch(
                    restore = { BackupManager.applyPendingRestore(this@AxonApp, JsonInstant) },
                    toastOnMain = this@AxonApp::toastOnMain,
                    keepPreUpgradeCopy = this@AxonApp::keepPreUpgradeCopy,
                )
            } finally {
                // Every DB user waits on this gate; the pre-upgrade copy above is already kept.
                bootRestoreGate.complete(Unit)
            }
        }

        // multi-GB temp archives can survive a failed restore or process
        // death (their cleanup paths never ran); sweep the single-use ones once per launch
        // (off main; a restore may be publishing while it runs, hence the gate).
        bootScope.launch {
            bootRestoreGate.await()
            runCatching { pruneStaleTempArchives(cacheDir) }
                .onFailure { Log.w(TAG, "temp archive sweep failed", it) }
        }

        // The logging configuration is an explicit injected value
        // (appModule), not a mutable BuildConfig-derived global. Install the snapshot once
        // the container is up; sub-:app modules read it through Logging.
        startKoin {
            androidLogger()
            androidContext(this@AxonApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        runCatching { Logging.install(get<me.rerere.common.android.LoggingConfig>()) }
            .onFailure { Log.w(TAG, "logging config install failed; using release-safe defaults", it) }
        // Damage in the search index alone keeps the database where it is; the index is rebuilt.
        me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.onSearchIndexDamaged = { repairSearchIndexIfMarked() }
        // An on-device model is the most memory the app holds, gigabytes: when Android asks for
        // memory back, llama.cpp unloads its model and LiteRT closes its engine, unless in use.
        registerComponentCallbacks(
            me.rerere.rikkahub.data.ai.local.LocalModelMemory(
                listOf(
                    { get<me.rerere.llamacpp.LlamaCppProvider>().onTrimMemory() },
                    { get<me.rerere.locallm.litert.LiteRtRuntime>().closeIfIdle() },
                ),
            ),
        )
        this.createNotificationChannel()
        // TTS playback exposes a MediaSession so lockscreen / headset /
        // car controls drive the same queue as the in-app TTS controller.
        // Built when the main thread is first idle, not in the middle of onCreate.
        android.os.Looper.myQueue().addIdleHandler {
            runCatching { me.rerere.rikkahub.service.TtsMediaSession.attach(this) }
                .onFailure { Log.w(TAG, "TTS media session attach failed", it) }
            false
        }

        // Restore any headless conversation IDs that survived a process kill; must run
        // before any cron worker fires so mark/unmark are consistent.
        HeadlessConversations.init(this)
        // Loaded this early so a chat that is used again can clear its interrupted-run mark
        // before the start-up sweep (which used to be the first to load it) ever runs.
        me.rerere.rikkahub.service.OrphanedHeadlessRuns.init(this)

        // Full-protocol round - crash-safe FTS sync bookkeeping (see FtsSyncGuard); must
        // exist before any writer runs so an interrupted commit/index pair is healed on
        // the next launch.
        FtsSyncGuard.init(this)

        // 2026-10-03 security pass - rewrap any legacy plaintext preferences stores
        // (settings / telegram / video-gen) into the AES-GCM envelope. Idempotent; runs
        // early so the plaintext window is one boot at most.
        migratePreferencesToEncryptedAtRest()
        me.rerere.rikkahub.costguards.BudgetAlertStateStore.init(
            java.io.File(filesDir, "cost/budget_alerts.json")
        )

        // Sweep orphan headless conversations created by workers that were killed mid-execute.
        // file/DB-touching sweeps run after the restore gate, off main.
        bootScope.launch {
            bootRestoreGate.await()
            // Off-main warm-up of the QuickJS native library (was a
            // synchronous load on the main thread, every process start).
            runCatching { com.whl.quickjs.android.QuickJSLoader.init() }
                .onFailure { Log.w(TAG, "QuickJS native load failed", it) }
            sweepOrphanHeadlessConversations()
            // 2026-10-03 perf round - once-a-day WAL checkpoint + PRAGMA optimize; the WAL
            // otherwise only checkpoints inside backup snapshots.
            refreshChatShortcuts()
            runDatabaseMaintenance()
        }

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // The once-per-launch sweep cluster (tmp/workspace cleanup, restore
        // follow-ups, FTS heal, embedding backfills, video-gen resume, ledger recovery,
        // crash sweeps, metadata refresh, launch counter) moved to runUserLaunchSweeps(),
        // fired on the first real foreground of a user launch (observer below).
        // The QuickJS native load moved OFF the main-thread boot
        // path: it warms in the background below and the first JS use self-initializes
        // (LocalTools eval_js; idempotent), so a JS run that beats the warm-up works.










        // One-time: seal SSH credential columns still stored
        // as plaintext by older installs (idempotent; sealed rows are skipped).
        get<AppScope>().launch(Dispatchers.IO) {
            // Room read+write; must not race a staged restore install.
            bootRestoreGate.await()
            runCatching {
                val migrated = get<me.rerere.rikkahub.data.repository.SshHostRepository>()
                    .reencryptPlaintextRows()
                if (migrated > 0) Log.i(TAG, "ssh secret sweep: sealed $migrated row(s)")
            }.onFailure { Log.w(TAG, "ssh secret sweep failed", it) }
        }

        // Start WebServer if enabled in settings
        startWebServerIfEnabled()


        // S10 - eagerly construct ChatService on IO (building it builds LocalTools, McpManager,
        // WorkflowEngine, TTS, SubAgentEngine and more; its lifecycle observer is posted to Main) and
        // post only the reply bubble's start to Main. Constructing it opens restored stores, so it
        // waits for the restore gate.
        get<AppScope>().launch(Dispatchers.IO) {
            buildOffMainThenStart(
                gate = { bootRestoreGate.await() },
                build = { eagerlyInitChatService() },
                startOnMain = { bubble ->
                    runCatching { bubble?.start() }.onFailure { Log.w(TAG, "reply bubble start failed", it) }
                },
            )
        }

        // Start Telegram bot if previously enabled — service is START_NOT_STICKY so OS won't
        // auto-revive it after a process kill; we need to bring it back ourselves.
        startTelegramBotIfEnabled()

        // Forge round - register the daily skill-foundry pass when enabled (the worker
        // itself no-ops when the toggle is off; cancelling keeps WorkManager tidy).
        startForgeWorkerIfEnabled()
        // Phase 4 - the nightly memory pass (yesterday's page, decay, due journal calls).
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            me.rerere.rikkahub.service.MemoryDreamWorker.schedule(this@AxonApp)
            runCatching { me.rerere.rikkahub.service.ResearchWatches.syncAtLaunch(this@AxonApp, get()) }
                .onFailure { Log.w(TAG, "research watch sync failed", it) }
        }
        // Places log: a force-stop or a reboot drops the location request. Re-request it only
        // when its PendingIntent is gone, so a process woken by a fix does not re-request.
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            try {
                me.rerere.rikkahub.data.phone.PlaceVisitTracker.resumeIfEnabled(this@AxonApp, onlyIfMissing = true)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "places log resume failed", e)
            }
        }
        // Intentions (memory plan 2): reload the armed cues so the notification listener and the
        // app hook know what to watch after a restart, and re-add the place geofences (a reboot
        // drops them; this runs at every process start, boot included).
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            try {
                get<me.rerere.rikkahub.data.intentions.Intentions>().resume()
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "intentions resume failed", e)
            }
        }
        startSafeBackupWorkerIfEnabled()

        // The Study was removed (2026-10-31): drop whatever an older install scheduled for it.
        retireStudyWork()
        startCommitmentNudgeWorkerIfEnabled()
        startRoomStandupWorker()

        // Free-search follow-up - one-time: give the search chain its keyless resilient
        // arms (Bing + Wikipedia) and pin the DuckDuckGo region.
        introduceFreeSearchStack()

        // Paper & Clay rollout - one-time: existing installs move to the Clay theme once.
        introduceClayTheme()

        // 2026-10-29 - the daily companion check-in was removed ("they are actually quite
        // annoying"). Existing installs still have its cron row; the Scheduled jobs page can
        // delete it, but only once he notices it, and a restored older backup brings it back.
        // Deleting the rows is the whole migration, and it is idempotent: a restored old backup
        // is cleaned on the next boot too.
        removeCompanionCheckIns()

        // 2026-10-29 P4 - load the execution job ledger and drop records past retention. Doing it
        // at boot (not lazily) means the first exec_jobs_list of a session is instant, and old log
        // files do not accumulate across months of use.
        startExecJobLedger()

        // Initialise the agent's `~` workspace at /data/data/<pkg>/files/workspace/.
        // Tools resolve `~` and `~/foo` paths to this dir, giving the LLM a stable
        // sandbox for `.learnings/`, scratch files, and skill state without scoped-
        // storage friction. Termux-style: private, persistent, OS-blessed.
        me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace.init(this)

        // TermuxPreferences is normally constructed transitively by the eager ChatService build
        // above (on IO since B9: ChatService -> LocalTools -> TermuxPreferences), which runs its
        // init{} restore + persister wiring for TermuxIntegration.lastVerifiedOkAtMs (GitHub #14).
        // This explicit touch is a decoupled safety net so that persistence still initializes
        // if that construction chain is later refactored or throws before reaching
        // termuxPreferences.
        // Constructs a restored DataStore; defer past the restore gate.
        deferUntilRestoredOnMain { eagerlyInitTermuxPreferences() }

        // Copy any default skills bundled in assets/default-skills/* into the user's skills
        // dir on first launch. SkillManager guards via a per-skill .seeded sentinel so this
        // is a one-time install — user edits / deletes are respected on subsequent launches.
        seedDefaultSkillsIfNeeded()


        // Phase 12: kick off the workflow trigger registry. It subscribes to the workflows
        // table and reconciles broadcast receivers / geofences / time_cron schedules with
        // every change. With zero enabled workflows, no receivers are registered.
        startWorkflowRegistry()

        // Phase-17 stability — register a network-change monitor that evicts OkHttp's
        // connection pool on every default-network transition. Fixes the post-Termux-
        // interactive-session "Unable to resolve host …" bug: when the user opens
        // Termux's terminal for `htop` the app backgrounds, Android may flip the
        // network into a restricted state, and the JVM's negative DNS cache plus
        // OkHttp's idle sockets keep the failure sticky after return. Eviction on the
        // next onAvailable forces a fresh DNS lookup + new socket on the next request.
        startNetworkChangeMonitor()






        // Run the launch-sweep cluster on the first real foreground of a user
        // launch: WorkManager-only wakeups never pay the full boot bill.
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : androidx.lifecycle.DefaultLifecycleObserver {
                private val sweepRan = java.util.concurrent.atomic.AtomicBoolean(false)
                override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
                    if (sweepRan.compareAndSet(false, true)) {
                        bootScope.launch {
                            bootRestoreGate.await()
                            // After the first frame has settled: the sweeps used to start
                            // during it and compete with the chat loading.
                            awaitMainThreadIdle()
                            kotlinx.coroutines.delay(LAUNCH_SWEEP_DELAY_MS)
                            runUserLaunchSweeps()
                        }
                    }
                }
            },
        )

        // Locked chats: mirror the setting for the readers without settings at hand, and lock
        // them again whenever the app leaves the screen.
        get<AppScope>().launch {
            // An undo restore swaps the settings file at start: a store opened before that would
            // keep the old one and write it back over the restored keys.
            bootRestoreGate.await()
            get<SettingsStore>().settingsFlowRaw
                // The placeholder served while the store is unreadable has no locked chats;
                // applying it would show them until the store reads again.
                .filter { !it.init }
                .map { it.lockedChatIds.toSet() }
                .distinctUntilChanged()
                .collect { ids -> me.rerere.rikkahub.data.lock.LockedChats.replace(ids) }
        }
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
                    me.rerere.rikkahub.data.lock.LockSession.lock()
                }
            },
        )

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    /** S11 - the launch sweeps' work, in the order they register it (see [LaunchSweepQueue]). */
    private val launchSweeps = LaunchSweepQueue()

    /** Queues one launch sweep's work behind the ones before it. */
    private fun sweep(block: suspend CoroutineScope.() -> Unit) = launchSweeps.add(block)

    /**
     * The once-per-launch sweep cluster. Every member is marker/flag-guarded
     * or naturally idempotent, so a background-only process start merely defers the work to
     * the next real user launch instead of paying it on every WorkManager wakeup.
     *
     * The sweeps are now an explicit ORDERED registry with stable
     * names. Each entry only queues its own off-main work (S11: the queue runs it one sweep after
     * another on one IO coroutine, see [LaunchSweepQueue]); the registry measures
     * the registration cost against [AppStartupBudget] so a newly added initializer cannot
     * silently stretch every launch. A throwing initializer is logged and skipped instead of
     * aborting the rest of boot.
     *
     * The order matters since the queue runs them one at a time (B9): the protective sweeps
     * come first (the pending-tool repair, the native-crash sweep that pins a crashing model to
     * the CPU, the exit reasons, the run recoveries, the launch count), the slow ones last (the
     * index rebuild after a restore, the managed-file walk). The models.dev refresh is a
     * network fetch and runs on its own launch, outside the queue.
     */
    private fun runUserLaunchSweeps() {
        val initializers = listOf(
            // Protective first: each guards against a crash, a lost run or a stuck chat.
            AppInitializer("run-chat-pending-tool-boot-repair") { runChatPendingToolBootRepair() },
            AppInitializer("sweep-local-llm-native-crashes") { sweepLocalLlmNativeCrashes() },
            AppInitializer("record-exit-reasons") { recordExitReasons() },
            AppInitializer("run-agent-run-boot-recovery") { runAgentRunBootRecovery() },
            AppInitializer("sweep-stranded-cron-run-rows") { sweepStrandedCronRunRows() },
            AppInitializer("sweep-orphaned-workflow-runs") { sweepOrphanedWorkflowRuns() },
            AppInitializer("increment-launch-count") { incrementLaunchCount() },
            AppInitializer("delete-temp-files") { deleteTempFiles() },
            AppInitializer("cleanup-tool-outputs") { cleanupToolOutputs() },
            AppInitializer("cleanup-workspace-temp-dirs") { cleanupWorkspaceTempDirs() },
            AppInitializer("check-workspace-integrity") { checkWorkspaceIntegrity() },
            AppInitializer("rearm-schedules-after-restore") { rearmSchedulesAfterRestore() },
            AppInitializer("apply-portable-credentials-after-restore") { applyPortableCredentialsAfterRestore() },
            AppInitializer("heal-pending-fts-sync") { healPendingFtsSync() },
            AppInitializer("repair-search-index-if-marked") { repairSearchIndexIfMarked() },
            AppInitializer("schedule-message-embedding-backfill") { scheduleMessageEmbeddingBackfill() },
            AppInitializer("schedule-memory-embedding-backfill") { scheduleMemoryEmbeddingBackfill() },
            AppInitializer("sweep-video-gen-tasks") { sweepVideoGenTasks() },
            AppInitializer("unfile-chats-of-missing-folders") { unfileChatsOfMissingFolders() },
            AppInitializer("prune-chat-bin") { pruneChatBin() },
            AppInitializer("finish-assistant-deletes") { finishAssistantDeletes() },
            AppInitializer("prune-notification-history") { pruneNotificationHistory() },
            AppInitializer("arm-auto-snapshot") { armAutoSnapshot() },
            // Its own launch (a network fetch, up to 2 minutes on a bad network): not queued.
            AppInitializer("refresh-model-metadata-if-stale") { refreshModelMetadataIfStale() },
            // Slow last: they can take long on a big history or a full disk.
            AppInitializer("rebuild-message-index-after-restore") { rebuildMessageIndexAfterRestore() },
            AppInitializer("sync-managed-files") { syncManagedFiles() },
        ).map { entry -> AppInitializer(entry.name) { launchSweeps.named(entry.name, entry.launch) } }
        val totalMs = measureStartupInitializers(
            initializers = initializers,
            clock = { android.os.SystemClock.elapsedRealtime() },
            onMeasured = { name, elapsedMs ->
                if (elapsedMs > AppStartupBudget.PER_INITIALIZER_WARN_MS) {
                    Log.w(TAG, "startup initializer '$name' took ${elapsedMs}ms")
                }
            },
            onFailure = { name, failure ->
                Log.w(TAG, "startup initializer '$name' failed", failure)
            },
        )
        if (totalMs > AppStartupBudget.REGISTRATION_BUDGET_MS) {
            Log.w(
                TAG,
                "startup initializer registration took ${totalMs}ms " +
                    "(budget ${AppStartupBudget.REGISTRATION_BUDGET_MS}ms)",
            )
        }
        // S11 - their work runs one after another, not all at once; a slow one is left to
        // finish while the queue moves on (LAUNCH_SWEEP_WAIT_MS).
        launchSweeps.start(
            scope = get<AppScope>() + Dispatchers.IO,
            onFailure = { name, failure -> Log.w(TAG, "launch sweep '$name' failed", failure) },
            onSlow = { name -> Log.w(TAG, "launch sweep '$name' still runs after ${LAUNCH_SWEEP_WAIT_MS}ms; the next ones go on") },
        )
    }

    /**
     * 2026-10-03 security pass - rewrites any legacy plaintext preferences store into the
     * wrapped (AES-GCM) form. Idempotent per store via an in-store flag; best-effort -
     * the stores still read fine if this fails, so failures are logged, never fatal.
     */
    private fun migratePreferencesToEncryptedAtRest() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Rewraps the very store files a credentials restore installs.
            bootRestoreGate.await()
            runCatching { me.rerere.rikkahub.data.datastore.migrateSettingsStoreToEncrypted(this@AxonApp) }
                .onFailure { Log.w(TAG, "settings store encryption migration failed", it) }
            runCatching { me.rerere.rikkahub.data.telegram.migrateTelegramStoreToEncrypted(this@AxonApp) }
                .onFailure { Log.w(TAG, "telegram store encryption migration failed", it) }
            runCatching { me.rerere.rikkahub.videogen.migrateVideoGenStoreToEncrypted(this@AxonApp) }
                .onFailure { Log.w(TAG, "video-gen store encryption migration failed", it) }
        }
    }

    /** ANRs and the system's kills of earlier processes, into the crash history (API 30+). */
    private fun recordExitReasons() {
        sweep {
            try {
                CrashHandler.recordExitReasons(this@AxonApp)
            } catch (e: Exception) {
                Log.w(TAG, "recording exit reasons failed", e)
            }
        }
    }

    /**
     * The on-device runtimes' launch sequence, in this order:
     *  1. the LiteRT runtime-version reset and the one-time GPU retry, in one store edit, so the
     *     retry still finds the CPU pin the old crash sweep left even when the runtime version
     *     changed in the same update (LocalRuntimePreferences.applyStartupResets);
     *  2. the per-launch wipe of the vision-unavailable list;
     *  3. the exit sweep (API 30+): durable markers that native work left in an earlier process
     *     are judged by how that process ended, and LiteRT native crashes the system recorded
     *     since this install are acted on once (see [sweepLocalRuntimeExits]). Below API 30
     *     there is nothing to judge them by, so they are cleared.
     *
     * Best-effort: each step logs its own failure and the next one still runs. A stuck app
     * start is worse than a skipped sweep.
     */
    private fun sweepLocalLlmNativeCrashes() {
        sweep {
            // The runtime store is one of the files a staged restore replaces.
            bootRestoreGate.await()
            val prefs = get<me.rerere.locallm.LocalRuntimePreferences>()
            val liteRt = get<me.rerere.locallm.litert.LiteRtRuntime>()
            val runtime = me.rerere.locallm.LocalRuntime.LiteRT
            try {
                val resets = prefs.runStartupResets(runtime)
                // The retry also wipes the GPU crash markers: the old ones held a bare `true`
                // with no time to judge them by, and each one pinned its model to the CPU.
                if (resets.gpuRetryRan) liteRt.resetGpuFallback()
                if (resets.sdkChanged || resets.gpuRetryRan) {
                    Log.w(
                        TAG,
                        "local runtime reset: runtimeVersionChanged=${resets.sdkChanged} " +
                            "gpuRetry=${resets.gpuRetryRan} oldCpuPinCleared=${resets.legacyCpuPinCleared}",
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "local runtime startup reset failed", e)
            }
            try {
                // Unconditionally, on every launch: stale flags can be left behind by transient
                // failures the runtime has since recovered from. If GPU vision really is broken
                // on this device, LiteRtRuntime.ensureLoaded re-stamps the model the moment it
                // sees a fresh failure, so the wipe never strands the app in a crash loop.
                val wiped = prefs.clearAllVisionUnavailable(runtime)
                if (wiped > 0) Log.i(TAG, "cleared $wiped vision-unavailable flag(s) for a fresh attempt")
            } catch (e: Exception) {
                Log.w(TAG, "clearing the vision-unavailable flags failed", e)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                // No exit records before API 30 (ApplicationExitInfo), so an earlier process's
                // marker cannot be judged: it goes, and pins nothing.
                try {
                    liteRt.clearCrashMarkers(liteRt.crashMarkersFromEarlierProcesses())
                    val loadGuard = me.rerere.llamacpp.LlamaCppLoadGuard(this@AxonApp)
                    loadGuard.markerFromEarlierProcess()?.let { loadGuard.clearEarlierMarker(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "clearing the local runtime markers failed", e)
                }
                return@sweep
            }
            try {
                sweepLocalRuntimeExits(prefs, liteRt)
            } catch (e: Exception) {
                Log.w(TAG, "local runtime exit sweep failed", e)
            }
        }
    }

    /**
     * Step 3 of the launch sequence above. Only exits after this install count: a crash of an
     * older build says nothing about this one.
     *  - LiteRT GPU markers: only a native crash of the process that armed one counts as a GPU
     *    crash and puts LiteRT on the CPU (until "Try GPU again"); every marker is cleared.
     *  - The llama.cpp load guard: a load that a memory kill or a native crash ended caps that
     *    model's context one size lower, so the next load is not killed the same way.
     * The newest exit seen is remembered, so a crash without a marker is acted on once.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun sweepLocalRuntimeExits(
        prefs: me.rerere.locallm.LocalRuntimePreferences,
        liteRt: me.rerere.locallm.litert.LiteRtRuntime,
    ) {
        val am = getSystemService(android.app.ActivityManager::class.java) ?: return
        val installedAtMs = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        // Pids start over after a reboot; markers from before it are matched only against exits
        // from before it (NativeExitSweep.exitOf).
        val bootAtMs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        val exits = am.getHistoricalProcessExitReasons(packageName, 0, 16)
            .filter { it.timestamp > installedAtMs }
            .map { exit ->
                me.rerere.locallm.ProcessExit(
                    timestampMs = exit.timestamp,
                    pid = exit.pid,
                    kind = when {
                        exit.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ->
                            me.rerere.locallm.ProcessExit.Kind.NATIVE_CRASH
                        exit.reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY ->
                            me.rerere.locallm.ProcessExit.Kind.LOW_MEMORY
                        // Some builds report a memory kill as a plain signal 9.
                        exit.reason == android.app.ApplicationExitInfo.REASON_SIGNALED &&
                            exit.status == android.system.OsConstants.SIGKILL ->
                            me.rerere.locallm.ProcessExit.Kind.SIGKILL
                        else -> me.rerere.locallm.ProcessExit.Kind.OTHER
                    },
                    description = exit.description,
                )
            }

        val runtime = me.rerere.locallm.LocalRuntime.LiteRT
        val markers = liteRt.crashMarkersFromEarlierProcesses()
        val crash = me.rerere.locallm.NativeExitSweep.inferGpuCrash(
            markers = markers,
            exits = exits,
            bootAtMs = bootAtMs,
            sinceMs = maxOf(installedAtMs, prefs.exitSweepWatermark()),
            lastUsedAccelerator = prefs.acceleratorFlow(runtime).first(),
            sdkVersion = prefs.currentSdkVersion,
            appVersion = "${BuildConfig.VERSION_NAME}@$installedAtMs",
        )
        // Every marker an earlier process left is settled now, crash or not.
        liteRt.clearCrashMarkers(markers)
        if (crash != null) {
            prefs.recordGpuCrash(runtime, crash)
            Log.w(
                TAG,
                "local runtime: native ${crash.accelerator} crash at ${crash.atMs}; LiteRT runs on " +
                    "the CPU until \"Try GPU again\" in Settings",
            )
        }

        val loadGuard = me.rerere.llamacpp.LlamaCppLoadGuard(this)
        loadGuard.markerFromEarlierProcess()?.let { marker ->
            me.rerere.llamacpp.LlamaCppLoadGuard.capAfter(marker, exits, bootAtMs)?.let { cap ->
                prefs.setContextCap(me.rerere.locallm.LocalRuntime.LlamaCpp, marker.fileName, cap)
                Log.w(
                    TAG,
                    "local runtime: ${marker.fileName} was killed while loading ${cap.failedContext} " +
                        "tokens of context; next load is capped at ${cap.maxContext}",
                )
            }
            loadGuard.clearEarlierMarker(marker)
        }

        exits.maxOfOrNull { it.timestampMs }?.let { prefs.setExitSweepWatermark(it) }
    }

    /**
     * Phase 24 — run the unified AgentRun ledger boot-recovery sweep once per process
     * start. Best-effort: a slow or failed sweep must never block app start, so it runs on
     * the IO dispatcher off [AppScope] and swallows its own failures.
     */
    private fun runAgentRunBootRecovery() {
        sweep {
            runCatching {
                get<me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery>().runRecovery()
                // Checkpoints of background research nobody resumed for a week.
                runCatching { get<me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore>().sweep() }
                    .onFailure { Log.w(TAG, "research checkpoint sweep failed", it) }
                // AFTER the ledger sweep flipped stranded rows to
                // process_lost, re-insert terminal chips into the sub-agent registry so each
                // affected parent chat shows the interrupted run instead of losing it.
                val recovered = me.rerere.rikkahub.subagent.SubAgentRunRecovery.recoverInto(
                    registry = get<me.rerere.rikkahub.subagent.SubAgentRegistry>(),
                    repo = get<me.rerere.rikkahub.data.agentrun.AgentRunRepository>(),
                )
                if (recovered > 0) {
                    Log.w(TAG, "recovered $recovered interrupted sub-agent run(s) into the registry")
                }
            }.onFailure {
                Log.w(TAG, "runAgentRunBootRecovery failed", it)
            }
        }
    }

    /**
     * Wall-clock at Application construction - effectively process start (this class is
     * created first). The boot/launch sweeps pass it so rows started by a PREVIOUS process
     * heal immediately instead of waiting out the staleness age window (10-BG-03).
     */
    internal val processStartMs: Long = System.currentTimeMillis()

    /**
     * Cron-ledger companion sweep - same heal as the boot receiver's `CronRunSweep`, run
     * once per process start. Best-effort on IO, like its siblings: a slow sweep must never
     * block app start.
     */
    private fun sweepStrandedCronRunRows() {
        sweep {
            runCatching {
                me.rerere.rikkahub.service.CronRunSweep.sweepAndNotify(
                    context = this@AxonApp,
                    runRepo = get<me.rerere.rikkahub.data.repository.ScheduledJobRunRepository>(),
                    repo = get<me.rerere.rikkahub.data.repository.ScheduledJobRepository>(),
                    processStartMs = processStartMs,
                )
            }.onFailure {
                Log.w(TAG, "sweepStrandedCronRunRows failed", it)
            }
        }
    }

    /**
     * Boot sweep for workflow rows a killed process left RUNNING.
     * Best-effort on IO like its siblings: without it a mid-run kill left no terminal row at
     * all (the run simply vanished from history).
     */
    private fun sweepOrphanedWorkflowRuns() {
        sweep {
            runCatching {
                // Phase 3 - durable runs: a run with a clean checkpoint resumes; one that died
                // inside a step that may have acted is closed, never repeated.
                val repository = get<me.rerere.rikkahub.workflow.repository.WorkflowRepository>()
                val all = me.rerere.rikkahub.workflow.execution.WorkflowCheckpoints.all(this@AxonApp)
                // A checkpoint written by THIS process belongs to a run that is still going: this
                // sweep runs at the first foreground, possibly hours after start, and resuming such a
                // run made its steps run twice. Only a dead process's checkpoints are recovered.
                val (live, checkpoints) = all.partition { it.epoch == me.rerere.rikkahub.service.LiveWork.epoch }
                // Only a run whose history row is still open resumes; a stray file never re-runs steps.
                val open = checkpoints.filter { repository.isRunning(it.runRowId) }
                (checkpoints - open.toSet()).forEach {
                    me.rerere.rikkahub.workflow.execution.WorkflowCheckpoints.clear(this@AxonApp, it.runRowId)
                }
                // A run that fired long ago is closed too: resuming it hours later sends a late
                // text or alarm. One that died inside an acting step stays "not repeated".
                val now = System.currentTimeMillis()
                val (resumable, stopped) = open.partition { it.isResumable() && !it.tooLateToResume(now) }
                val (interrupted, late) = stopped.partition { !it.isResumable() }
                interrupted.forEach { cp ->
                    repository.closeInterruptedRun(cp.runRowId, cp.nextIndex)
                    me.rerere.rikkahub.workflow.execution.WorkflowCheckpoints.clear(this@AxonApp, cp.runRowId)
                }
                late.forEach { cp ->
                    repository.closeLateRun(cp.runRowId)
                    me.rerere.rikkahub.workflow.execution.WorkflowCheckpoints.clear(this@AxonApp, cp.runRowId)
                }
                val recovered = repository.recoverOrphanedRuns(keep = (resumable + live).map { it.runRowId })
                val engine = get<me.rerere.rikkahub.workflow.execution.WorkflowEngine>()
                // Each resume runs the rest of its workflow (waits, model steps): detached, as it
                // always was, so the next sweeps never wait for it.
                resumable.forEach { cp ->
                    get<AppScope>().launch(Dispatchers.IO) {
                        runCatching { engine.resume(cp) }
                            .onFailure { Log.w(TAG, "resuming workflow run ${cp.runRowId} failed", it) }
                    }
                }
                if (recovered > 0) {
                    Log.w(TAG, "sweepOrphanedWorkflowRuns: flipped $recovered stranded workflow run(s) to process_lost")
                }
            }.onFailure {
                Log.w(TAG, "sweepOrphanedWorkflowRuns failed", it)
            }
        }
    }

    /**
     * Phase 8.3 - boot sweep for conversations wedged on an orphaned Pending tool part
     * (see ChatService.repairOrphanedPendingToolsOnBoot). Best-effort on IO: a slow or
     * failed repair must never block app start.
     */
    private fun runChatPendingToolBootRepair() {
        sweep {
            runCatching {
                get<me.rerere.rikkahub.service.ChatService>().repairOrphanedPendingToolsOnBoot()
            }.onFailure {
                Log.w(TAG, "runChatPendingToolBootRepair failed", it)
            }
        }
    }

    private fun startWorkflowRegistry() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Subscribes to the jobs DB; do not race a staged restore install.
            bootRestoreGate.await()
            runCatching {
                val registry = get<me.rerere.rikkahub.workflow.trigger.TriggerRegistry>()
                val engine = get<me.rerere.rikkahub.workflow.execution.WorkflowEngine>()
                registry.setEngineCallback(engine.triggerCallback)
                registry.start()
            }.onFailure {
                Log.e(TAG, "startWorkflowRegistry failed", it)
            }
        }
    }

    private fun startNetworkChangeMonitor() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val client = get<okhttp3.OkHttpClient>()
                me.rerere.rikkahub.utils.NetworkChangeMonitor.start(this@AxonApp, client)
            }.onFailure {
                Log.w(TAG, "startNetworkChangeMonitor failed", it)
            }
        }
    }

    /**
     * 2026-10-03 perf round - daily maintenance of the main DB (WAL checkpoint TRUNCATE +
     * PRAGMA optimize). Gated by a timestamp marker so it runs at most once per day;
     * best-effort on the IO scope so nothing blocks startup.
     */
    /**
     * Recent chats as dynamic launcher shortcuts (the static ones cover
     * actions; these cover destinations). Best-effort: launchers may refuse or cap.
     */
    private fun refreshChatShortcuts() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                // Load-guarded read (BootRestoreGateCoverageTest): the fresh-process
                // placeholder must never drive work.
                val settings = get<me.rerere.rikkahub.data.datastore.SettingsStore>()
                    .settingsFlowRaw.first()
                val recent = get<ConversationRepository>()
                    .getRecentConversations(settings.assistantId, limit = 4)
                val manager = getSystemService(android.content.pm.ShortcutManager::class.java)
                    ?: return@runCatching
                val shortcuts = recent.map { conversation ->
                    android.content.pm.ShortcutInfo.Builder(this@AxonApp, "chat_${conversation.id}")
                        .setShortLabel(
                            conversation.title.ifBlank {
                                getString(me.rerere.rikkahub.R.string.chat_page_new_message)
                            }.take(24),
                        )
                        .setLongLabel(conversation.title.take(60))
                        .setIcon(
                            android.graphics.drawable.Icon.createWithResource(
                                this@AxonApp,
                                me.rerere.rikkahub.R.drawable.ic_lucide_message_plus,
                            ),
                        )
                        .setIntent(
                            android.content.Intent(this@AxonApp, me.rerere.rikkahub.RouteActivity::class.java).apply {
                                action = android.content.Intent.ACTION_VIEW
                                putExtra("conversationId", conversation.id.toString())
                            },
                        )
                        .build()
                }
                manager.setDynamicShortcuts(shortcuts)
            }.onFailure { Log.w(TAG, "dynamic shortcut refresh failed", it) }
        }
    }

    private fun runDatabaseMaintenance() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                // The cheap part (WAL checkpoint, planner stats, prunes). VACUUM and the memory
                // upkeep run in DatabaseMaintenanceWorker while the phone charges and idles.
                me.rerere.rikkahub.data.db.DatabaseMaintenance.runIfDue(
                    database = get<me.rerere.rikkahub.data.db.AppDatabase>(),
                    markerFile = java.io.File(filesDir, "db/maintenance.txt"),
                )
                me.rerere.rikkahub.data.db.DatabaseMaintenanceWorker.schedule(this@AxonApp)
            }.onFailure { Log.w(TAG, "runDatabaseMaintenance failed", it) }
        }
    }

    /**
     * Interrupted background runs are kept, renamed and TTL-deleted,
     * never silently deleted at launch.
     *
     * When a worker is killed between HeadlessConversations.mark() and unmark(), the
     * conversation ID remains in SharedPreferences. The old sweep deleted those
     * conversations immediately, which destroyed the completed work's record AND broke the
     * completion notification's deep link (it opened a conversation that no longer existed).
     *
     * New behaviour: mark the conversation title "[Interrupted] …", persist its id in
     * [OrphanedHeadlessRuns], notify the user, and delete it only after 7 days. A run
     * interrupted on a previous boot but already expired is deleted here.
     */
    private fun sweepOrphanHeadlessConversations() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                bootRestoreGate.await()
                me.rerere.rikkahub.service.OrphanedHeadlessRuns.init(this@AxonApp)
                val convRepo = get<me.rerere.rikkahub.data.repository.ConversationRepository>()
                val chatService = get<me.rerere.rikkahub.service.ChatService>()
                val telegramChats = get<me.rerere.rikkahub.data.db.dao.TelegramChatDao>()
                suspend fun isOwnerChannel(id: kotlin.uuid.Uuid) =
                    telegramChats.getByConversationId(id.toString()) != null

                // 0) Marks that must never reach the delete: the owner's Telegram chat, a room, a
                // chat used again since it was marked, or one that no longer exists.
                val released = me.rerere.rikkahub.service.releaseStaleOrphanMarks(
                    marks = me.rerere.rikkahub.service.OrphanedHeadlessRuns.all(),
                    titlePrefix = INTERRUPTED_TITLE_PREFIX,
                    view = { id ->
                        val conv = convRepo.getConversationById(id)
                        me.rerere.rikkahub.service.OrphanMarkView(
                            exists = conv != null,
                            isRoom = conv?.roomMode?.isRoom == true,
                            isOwnerChannel = isOwnerChannel(id),
                            updatedAtMs = conv?.updateAt?.toEpochMilli() ?: 0L,
                            title = conv?.title.orEmpty(),
                        )
                    },
                    clear = { id -> me.rerere.rikkahub.service.OrphanedHeadlessRuns.clear(id) },
                    rename = { id, title ->
                        runCatching { chatService.renameConversation(id, title) }
                            .onFailure { Log.w(TAG, "interrupted-title restore failed for $id", it) }
                    },
                )
                if (released.isNotEmpty()) {
                    Log.i(TAG, "sweepOrphanHeadlessConversations: released ${released.size} mark(s) on chats still in use")
                }

                // 1) Expired interrupted runs: finally delete them.
                val expired = me.rerere.rikkahub.service.OrphanedHeadlessRuns.pruneExpired()
                // A room is the owner's own chat (a Telegram turn marks it for its tools), never a
                // throwaway background run.
                expired.forEach { id ->
                    runCatching {
                        convRepo.getConversationById(id)?.takeIf { !it.roomMode.isRoom }?.let { conv ->
                            Log.i(TAG, "sweepOrphanHeadlessConversations: TTL-expired interrupted conv $id")
                            chatService.deleteConversation(conv)
                        }
                    }.onFailure { Log.w(TAG, "TTL delete failed for $id", it) }
                }

                // 2) This boot's leftovers: keep them, make them self-explanatory, remember expiry.
                // Sweep exactly what init() restored (previous-process
                // leftovers): a run marked since boot must never be swept mid-flight.
                val orphanIds = HeadlessConversations.restoredIds()
                if (orphanIds.isEmpty()) return@runCatching
                Log.i(TAG, "sweepOrphanHeadlessConversations: found ${orphanIds.size} interrupted candidate(s)")
                var kept = 0
                for (id in orphanIds) {
                    runCatching {
                        // A turn running right now (a Telegram message that arrived before this
                        // sweep) re-marked its own chat: its mark is live, not a leftover.
                        if (id in chatService.generatingConversationIds()) return@runCatching
                        val conv = convRepo.getConversationById(id)
                        // The owner's Telegram chat is never a throwaway run: a crash mid-turn
                        // leaves its chat exactly as it was. Same for a chat holding earlier
                        // runs (the Daily brief's one chat): a crash must not delete its history.
                        if (conv != null && !conv.roomMode.isRoom && !isOwnerChannel(id) &&
                            !me.rerere.rikkahub.service.holdsMoreThanOneRun(conv.currentMessages)
                        ) {
                            if (!conv.title.startsWith(INTERRUPTED_TITLE_PREFIX)) {
                                runCatching {
                                    chatService.renameConversation(
                                        id,
                                        INTERRUPTED_TITLE_PREFIX + " " + conv.title,
                                    )
                                }.onFailure { Log.w(TAG, "interrupted-title rename failed for $id", it) }
                            }
                            me.rerere.rikkahub.service.OrphanedHeadlessRuns.mark(id)
                            kept++
                        }
                        HeadlessConversations.unmark(id)
                    }.onFailure { Log.w(TAG, "sweepOrphanHeadlessConversations: error for $id", it) }
                }
                if (kept > 0) {
                    notifyInterruptedBackgroundRuns(kept)
                    Log.i(TAG, "sweepOrphanHeadlessConversations: kept $kept interrupted run(s) for 7 days")
                }
            }.onFailure {
                Log.e(TAG, "sweepOrphanHeadlessConversations failed", it)
            }
        }
    }

    /** One summary notification; its action opens the run center (the deep links stay valid). */
    private fun notifyInterruptedBackgroundRuns(count: Int) {
        runCatching {
            val intent = android.content.Intent(this, RouteActivity::class.java)
                .setAction(ACTION_OPEN_RUNS)
            val pending = android.app.PendingIntent.getActivity(
                this,
                INTERRUPTED_NOTIFICATION_REQUEST,
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            me.rerere.rikkahub.utils.NotificationUtil.notify(
                this,
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                INTERRUPTED_NOTIFICATION_ID,
            ) {
                title = getString(R.string.headless_orphan_notification_title)
                content = resources.getQuantityString(
                    R.plurals.headless_orphan_notification_body,
                    count,
                    count,
                )
                autoCancel = true
                useBigTextStyle = true
                contentIntent = pending
            }
        }.onFailure { Log.w(TAG, "interrupted-run notification failed", it) }
    }

    private fun incrementLaunchCount() {
        sweep {
            // A full settings write: it must not land under a staged restore's settings
            // install, and must be derived from loaded settings, never the placeholder.
            bootRestoreGate.await()
            runCatching {
                val store = get<SettingsStore>()
                store.update { it.copy(launchCount = it.launchCount + 1) }
                Log.i(TAG, "incrementLaunchCount: ${store.settingsFlowRaw.first().launchCount}")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun keepPreUpgradeCopy() {
        me.rerere.rikkahub.data.sync.PreUpgradeSnapshot.keepIfUpgrading(
            databaseFile = getDatabasePath(me.rerere.rikkahub.data.db.SQLiteConfiguration.DATABASE_NAME),
            directory = me.rerere.rikkahub.data.sync.AutoSnapshotRunner.snapshotDirectory(noBackupFilesDir),
            currentVersion = me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION,
            now = java.time.LocalDateTime.now(),
        )
    }

    /**
     * Builds ChatService (off Main, S10: ChatService.<init> posts its lifecycle observer to Main
     * itself) and the floating reply bubble that follows the chats' replies; the bubble is
     * returned for its start on Main, null when either could not be built.
     */
    private fun eagerlyInitChatService(): me.rerere.rikkahub.service.bubble.ReplyBubbleController? = try {
        get<me.rerere.rikkahub.service.ChatService>()
        runCatching { get<me.rerere.rikkahub.service.bubble.ReplyBubbleController>() }
            .onFailure { Log.w(TAG, "reply bubble unavailable", it) }
            .getOrNull()
    } catch (t: Throwable) {
        Log.e(TAG, "eagerlyInitChatService failed", t)
        null
    }

    // Decoupled safety net: normally a no-op since the eager ChatService build constructs
    // TermuxPreferences transitively; kept independent in case that chain changes.
    private fun eagerlyInitTermuxPreferences() {
        try {
            get<me.rerere.rikkahub.data.preferences.TermuxPreferences>()
        } catch (t: Throwable) {
            Log.e(TAG, "eagerlyInitTermuxPreferences failed", t)
        }
    }

    /**
     * Main-thread boot initializers (the Termux prefs touch; ChatService is built on IO since B9,
     * see buildOffMainThenStart) must not race a staged restore install; defer them until it settles.
     */
    private fun deferUntilRestoredOnMain(block: () -> Unit) {
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            kotlinx.coroutines.withContext(Dispatchers.Main) { block() }
        }
    }

    private fun startTelegramBotIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            // The bot store is a restored file; wait for the install to settle.
            bootRestoreGate.await()
            runCatching {
                val cfg = get<me.rerere.rikkahub.data.telegram.TelegramBotPreferences>().current()
                if (cfg.isUsable) {
                    Log.i(TAG, "startTelegramBotIfEnabled: re-starting bot service")
                    me.rerere.rikkahub.service.TelegramBotService.start(this@AxonApp)
                    // Defense-in-depth against OEM aggressive task-killing: a 30-min
                    // periodic health probe re-starts the service if anything killed it
                    // outside our control. Idempotent — uses ExistingPeriodicWorkPolicy.KEEP.
                    me.rerere.rikkahub.service.TelegramBotHealthWorker.schedule(this@AxonApp)
                } else {
                    me.rerere.rikkahub.service.TelegramBotHealthWorker.cancel(this@AxonApp)
                }
            }.onFailure {
                Log.e(TAG, "startTelegramBotIfEnabled failed", it)
            }
        }
    }

    /**
     * Forge round - schedule/cancel the daily foundry pass based on the current toggle.
     * The worker re-checks the toggle at run time; this only keeps the periodic registration
     * in sync with the setting so a disabled Forge never wakes the device.
     */
    private fun startForgeWorkerIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Do not race a staged restore install.
            bootRestoreGate.await()
            runCatching {
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.forgeEnabled) {
                    me.rerere.rikkahub.service.ForgeWorker.schedule(this@AxonApp)
                } else {
                    me.rerere.rikkahub.service.ForgeWorker.cancel(this@AxonApp)
                }
            }.onFailure {
                Log.e(TAG, "startForgeWorkerIfEnabled failed", it)
            }
        }
    }

    /** Keeps the daily safe-backup registration in sync with its switch (the worker re-checks). */
    private fun startSafeBackupWorkerIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            runCatching {
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.init) return@runCatching
                if (settings.safeBackupEnabled) {
                    me.rerere.rikkahub.service.SafeBackupWorker.schedule(this@AxonApp)
                } else {
                    me.rerere.rikkahub.service.SafeBackupWorker.cancel(this@AxonApp)
                }
                // A daily run the phone keeps stopping, or one that never runs at all, is noticed
                // here too, not only after a run that finished.
                val now = System.currentTimeMillis()
                me.rerere.rikkahub.service.SafeBackupWorker.noticeAtLaunch(this@AxonApp, settings, now)
            }.onFailure {
                Log.e(TAG, "startSafeBackupWorkerIfEnabled failed", it)
            }
        }
    }

    /**
     * Free-search follow-up - one-time migration: append the keyless resilient engines
     * (Bing, Wikipedia) to whatever the owner already configured and pin the DuckDuckGo
     * region when blank. Flag-guarded so an engine the owner later removes stays removed.
     * Research upgrade R2.2 - installs that already ran it get Yahoo appended once, at the end.
     */
    private fun introduceFreeSearchStack() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Do not race a staged restore install.
            bootRestoreGate.await()
            runCatching {
                val store = get<SettingsStore>()
                val current = store.settingsFlowRaw.first()
                if (current.searchStackIntroduced && current.yahooSearchIntroduced) return@runCatching
                store.update { s ->
                    s.copy(
                        searchServices = if (!s.searchStackIntroduced) {
                            me.rerere.search.withFreeSearchStack(s.searchServices)
                        } else if (s.searchServices.none { it is me.rerere.search.SearchServiceOptions.YahooLocalOptions }) {
                            s.searchServices + me.rerere.search.SearchServiceOptions.YahooLocalOptions()
                        } else {
                            s.searchServices
                        },
                        searchStackIntroduced = true,
                        yahooSearchIntroduced = true,
                    )
                }
            }.onFailure {
                Log.e(TAG, "introduceFreeSearchStack failed", it)
            }
        }
    }

    /**
     * Paper & Clay rollout - one-time: switch an existing install to the Clay theme with
     * wallpaper colours off. Flag-guarded, so a theme the owner picks afterwards stays.
     */
    private fun introduceClayTheme() {
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            runCatching { applyClaySwitchOnce(get<SettingsStore>()) }
                .onFailure { Log.e(TAG, "introduceClayTheme failed", it) }
            runCatching { applyOwnerRoundMigrationsOnce(get<SettingsStore>()) }
                .onFailure { Log.e(TAG, "owner round migrations failed", it) }
            runCatching { applyAutoCompactionOnce(get<SettingsStore>()) }
                .onFailure { Log.e(TAG, "auto compaction default failed", it) }
        }
    }

    private suspend fun applyClaySwitchOnce(store: SettingsStore) {
        if (store.settingsFlowRaw.first().claySwitchApplied) return
        store.update { it.withClaySwitch() }
    }

    private suspend fun applyAutoCompactionOnce(store: SettingsStore) {
        val current = store.settingsFlowRaw.first()
        if (current.autoCompactionDefaultApplied && current.autoSnapshotDefaultApplied) return
        // The weekly copy on this phone is switched on once the same way.
        store.update { it.withAutoCompactionOnce().withAutoSnapshotOnce() }
        // Arm the weekly copy now: the launch check may have read the old setting and left it off.
        val fresh = store.settingsFlowRaw.first()
        me.rerere.rikkahub.data.sync.AutoSnapshotRunner.scheduleNext(
            context = this,
            enabled = fresh.autoSnapshotEnabled,
            lastRunAtEpochMs = fresh.autoSnapshotLastRunAt,
            intervalDays = fresh.autoSnapshotIntervalDays,
        )
    }

    /** One-time settings moves of the 2026-11-05 owner round (lean context, retired provider). */
    private suspend fun applyOwnerRoundMigrationsOnce(store: SettingsStore) {
        val current = store.settingsFlowRaw.first()
        if (current.leanContextApplied && current.legacyProviderRemoved && current.providersTidied) return
        store.update { it.withLeanContext().withoutLegacyUpstreamProvider().withTidyProviders() }
    }

    /**
     * 2026-10-29 - delete leftover daily check-in jobs.
     *
     * Runs on every boot rather than behind a flag: the cleanup is the migration, so a restore of
     * an older archive (which still carries the row) is handled by the same pass.
     */
    private fun removeCompanionCheckIns() {
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            runCatching {
                val repo = get<me.rerere.rikkahub.data.repository.ScheduledJobRepository>()
                val scheduler = get<me.rerere.rikkahub.service.CronJobScheduler>()
                val all = repo.getAll()
                val stale = me.rerere.rikkahub.service.CompanionCheckInCleanup.staleJobIds(all)
                if (stale.isEmpty()) return@runCatching
                stale.forEach { id ->
                    runCatching { scheduler.cancel(id) }
                        .onFailure { Log.w(TAG, "cancel check-in $id failed", it) }
                    repo.deleteById(id)
                }
                Log.i(TAG, "removed ${stale.size} daily check-in job(s)")
            }.onFailure {
                Log.w(TAG, "check-in cleanup failed", it)
            }
        }
    }

    /**
     * 2026-10-29 P4 - bring the job ledger up: load what survived the last process, prune expired
     * records and their log files.
     */
    private fun startExecJobLedger() {
        val store = get<me.rerere.rikkahub.data.ai.exec.ExecJobStore>()
        me.rerere.rikkahub.data.ai.exec.ExecJobs.init(store)
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            runCatching {
                store.load()
                store.prune()
            }.onFailure { Log.w(TAG, "exec job ledger init failed", it) }
            // Work whose end was never reported (Axon or Termux killed, a reboot) is settled now
            // instead of being listed as running for good.
            try {
                me.rerere.rikkahub.data.ai.tools.local.TermuxReconciler.reconcile(this@AxonApp, store)
            } catch (e: Exception) {
                Log.w(TAG, "termux job reconcile failed", e)
            }
        }
    }

    /**
     * The Study ("Her Own Life") was removed on 2026-10-31. An install that had it enabled
     * still holds its periodic and one-off work under these unique names (WorkManager would
     * fail to build the deleted worker class on every period) and its notification channel.
     * Its three tables stay, unused, so old archives keep restoring.
     */
    private fun retireStudyWork() {
        val prefs = getSharedPreferences("app_once", MODE_PRIVATE)
        if (prefs.getBoolean("study_work_retired", false)) return
        runCatching {
            val workManager = androidx.work.WorkManager.getInstance(this)
            listOf("study_sessions_daily", "study_session_manual", "study_session_catchup")
                .forEach { workManager.cancelUniqueWork(it) }
            getSystemService(android.app.NotificationManager::class.java)
                ?.deleteNotificationChannel("study_showings")
            prefs.edit { putBoolean("study_work_retired", true) }
        }.onFailure { Log.w(TAG, "retiring Study work failed", it) }
    }

    private fun cleanupWorkspaceTempDirs() {
        sweep {
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs()
            }.onFailure {
                Log.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
        }
    }

    private fun seedDefaultSkillsIfNeeded() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Writes into the skills dir a staged restore may install over.
            bootRestoreGate.await()
            runCatching {
                get<me.rerere.rikkahub.data.files.SkillManager>().seedDefaultSkillsIfNeeded()
            }.onFailure {
                Log.e(TAG, "seedDefaultSkillsIfNeeded failed", it)
            }
        }
    }

    private fun checkWorkspaceIntegrity() {
        sweep {
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                Log.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
        }
    }

    private fun deleteTempFiles() {
        sweep {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun cleanupToolOutputs() {
        sweep {
            runCatching {
                val dir = File(filesDir, FileFolders.TOOL_OUTPUTS)
                if (!dir.exists()) return@runCatching
                val now = System.currentTimeMillis()
                // Age-based retention (30 days), not delete-at-launch: persisted messages
                // reference /tool_outputs/<id>.txt in their text, so wiping the folder on
                // every start left dangling 'cat /tool_outputs/...' advice in history.
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && shouldRetireToolOutput(file.lastModified(), now)) {
                        if (!file.delete()) Log.w(TAG, "Could not retire tool output ${file.name}")
                    }
                }
            }.onFailure {
                Log.w(TAG, "cleanupToolOutputs failed", it)
            }
        }
    }

    /**
     * Consumes the marker written by [BackupManager.applyPendingRestore] when a restore
     * swapped the database. Best-effort: on failure the marker survives and the next
     * launch retries the rebuild.
     */
    /** Arms the restored scheduled jobs, time triggers and to-do alarms (see [me.rerere.rikkahub.service.rearmAfterRestore]). */
    private fun rearmSchedulesAfterRestore() {
        val marker = File(noBackupFilesDir, me.rerere.rikkahub.service.CRON_REARM_MARKER)
        if (!marker.exists()) return
        sweep {
            bootRestoreGate.await()
            try {
                me.rerere.rikkahub.service.rearmAfterRestore(
                    marker,
                    rearmJobs = { get<me.rerere.rikkahub.service.CronJobScheduler>().rearmAllEnabled() },
                    rearmTriggers = { get<me.rerere.rikkahub.workflow.trigger.TriggerRegistry>().rearmTimeTriggers() },
                    rearmTodos = { me.rerere.rikkahub.service.rearmCommitmentDueAlarms(this@AxonApp, get()) },
                )
            } catch (e: Exception) {
                Log.w(TAG, "re-arming schedules after a restore failed; will retry next launch", e)
            }
        }
    }

    private val searchIndexRepairStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * SQLite reported damage that the quick check put in the search index only. Drops and
     * rebuilds the index, one repair at a time; the note goes on success and a later damage can be
     * repaired again. A failed repair is not retried in this process (it cannot loop), only on the
     * next launch.
     */
    private fun repairSearchIndexIfMarked() {
        if (!me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.searchIndexRepairMarked(this)) return
        if (!searchIndexRepairStarted.compareAndSet(false, true)) return
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching { get<ConversationRepository>().repairAndRebuildIndexes() }
                .onSuccess { chats ->
                    me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.clearSearchIndexRepair(this@AxonApp)
                    Log.i(TAG, "damaged search index rebuilt in place ($chats chats)")
                    // The quick check passes a damaged ordinary index as "ok" and the database stays
                    // open: every index is rebuilt once too. Its failure does not undo the search repair.
                    try {
                        get<ConversationRepository>().reindexAll()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "REINDEX after the search index repair failed", e)
                    }
                    searchIndexRepairStarted.set(false)
                }
                .onFailure { Log.w(TAG, "search index repair failed; will retry next launch", it) }
        }
    }

    private fun rebuildMessageIndexAfterRestore() {
        val marker = File(noBackupFilesDir, BackupManager.FTS_REBUILD_MARKER)
        if (!marker.exists()) return
        sweep {
            runCatching {
                // The restored database brings its own index and embeddings; only a missing
                // keyword index is rebuilt (the full rebuild re-embedded the whole history).
                get<ConversationRepository>().rebuildSearchIndexIfMissing()
            }.onSuccess {
                marker.delete()
            }.onFailure {
                Log.w(TAG, "Message index rebuild after restore failed; will retry next launch", it)
            }
        }
    }

    /**
     * Consume the portable credential snapshots a restore installed under
     * files/portable-datastore (telegram_bot / video_gen plaintext JSON). Applied through
     * the stores' own write paths so the local keystore key re-wraps them; files are
     * deleted on success and retried next launch on failure.
     */
    private fun applyPortableCredentialsAfterRestore() {
        sweep {
            runCatching { get<BackupManager>().applyPortableCredentials() }
                .onFailure { Log.w(TAG, "Portable credential apply failed; will retry next launch", it) }
        }
    }

    /**
     * Full-protocol round - consume [FtsSyncGuard] ids left by a process death between a
     * conversation commit and its FTS index write. Bounded to the leftover ids; each
     * success clears its own entry so a crash mid-heal retries only what remains.
     */
    private fun healPendingFtsSync() {
        val pending = FtsSyncGuard.pendingIds()
        if (pending.isEmpty()) return
        sweep {
            runCatching {
                val repo = get<ConversationRepository>()
                pending.forEach { id ->
                    val uuid = runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                    if (uuid == null) {
                        FtsSyncGuard.clearPending(id)
                        return@forEach
                    }
                    runCatching { repo.reindexConversation(uuid) }
                        .onSuccess { indexed ->
                            if (indexed) {
                                FtsSyncGuard.clearPending(id)
                            } else {
                                // The crash was mid-DELETE: the
                                // conversation is gone, so drop its orphaned index rows
                                // instead of re-indexing (reindex returns false here).
                                runCatching { repo.dropOrphanedIndexRows(uuid) }
                                    .onSuccess { FtsSyncGuard.clearPending(id) }
                                    .onFailure { Log.w(TAG, "FTS delete-heal failed for $id", it) }
                            }
                        }
                        .onFailure { Log.w(TAG, "FTS heal failed for $id", it) }
                }
            }.onFailure { Log.w(TAG, "FTS heal sweep failed", it) }
        }
    }

    /**
     * Full-protocol round - one bounded embedding-backfill pass per launch
     * (backfill() had zero callers; see MessageEmbeddingService.scheduleBackfillOnStart).
     */
    private fun scheduleMessageEmbeddingBackfill() {
        runCatching { get<MessageEmbeddingService>().scheduleBackfillOnStart() }
            .onFailure { Log.w(TAG, "embedding backfill schedule failed", it) }
    }

    /** Memory-side vector backfill at launch. The gateway is registered
     *  as the EmbeddingGateway interface, so resolve through it and downcast. */
    private fun scheduleMemoryEmbeddingBackfill() {
        runCatching {
            (get<me.rerere.rikkahub.data.ai.memory.EmbeddingGateway>() as? me.rerere.rikkahub.data.ai.memory.MemoryEmbeddingService)
                ?.scheduleBackfillOnStart()
        }.onFailure { Log.w(TAG, "memory embedding backfill schedule failed", it) }
    }

    /**
     * Full-protocol round - the boot/resume sweep for video-generation tasks (see
     * VideoGenRepository.resumeSweep): re-enqueues rows orphaned by a process death,
     * re-delivers skipped terminal notifications and applies retention.
     */
    private fun sweepVideoGenTasks() {
        sweep {
            runCatching { get<me.rerere.rikkahub.videogen.VideoGenRepository>().resumeSweep() }
                .onFailure { Log.w(TAG, "video gen resume sweep failed", it) }
        }
    }

    /**
     * Chats an earlier merge from a backup put into folders that do not exist here: in no list, only
     * found by search. Not the same for chats whose assistant is missing: if the settings ever failed
     * to load, that would move every chat.
     */
    private fun unfileChatsOfMissingFolders() {
        sweep {
            bootRestoreGate.await()
            runCatching { get<me.rerere.rikkahub.data.db.AppDatabase>().conversationDao().unfileFromMissingFolders() }
                .onSuccess { shown -> if (shown > 0) Log.i(TAG, "unfileChatsOfMissingFolders: $shown chats back in the sidebar") }
                .onFailure { Log.w(TAG, "unfiling the chats of missing folders failed; the next start tries again", it) }
        }
    }

    /** "Recently deleted" chats older than 30 days go for good, with their files. */
    private fun pruneChatBin() {
        sweep {
            bootRestoreGate.await()
            runCatching { get<me.rerere.rikkahub.service.ChatService>().pruneChatBin() }
                .onSuccess { pruned -> if (pruned > 0) Log.i(TAG, "pruneChatBin: $pruned chats deleted for good") }
                .onFailure { Log.w(TAG, "chat bin prune failed", it) }
        }
    }

    /** An assistant deletion a restart cut short (its chats half gone) is finished. */
    private fun finishAssistantDeletes() {
        sweep {
            bootRestoreGate.await()
            runCatching { get<me.rerere.rikkahub.service.AssistantDeletion>().resumePending() }
                .onFailure { Log.w(TAG, "finishing a cut-short assistant deletion failed; the next start tries again", it) }
        }
    }

    /** The notification history keeps 3 days (the nightly pass needs charging + idle). */
    private fun pruneNotificationHistory() {
        sweep {
            bootRestoreGate.await()
            runCatching { get<me.rerere.rikkahub.data.notifications.NotificationHistoryStore>().prune() }
                .onSuccess { pruned -> if (pruned > 0) Log.i(TAG, "pruneNotificationHistory: $pruned rows deleted") }
                .onFailure { Log.w(TAG, "notification history prune failed", it) }
        }
    }

    private fun syncManagedFiles() {
        sweep {
            runCatching {
                val filesManager = get<FilesManager>()
                // Deleted chat files whose undo window passed before the process ended.
                filesManager.purgeChatTrash()
                filesManager.syncFolder()
                // After a backup restore (or an out-of-app delete) rows can reference files
                // that no longer exist; drop them so attachments stop offering ghosts.
                val pruned = filesManager.pruneMissingFiles()
                if (pruned > 0) Log.i(TAG, "syncManagedFiles: pruned $pruned missing-file rows")
                // Files the agent deleted, once their week in the agent trash is up.
                val emptied = me.rerere.rikkahub.data.ai.tools.local.AgentTrash.purgeExpired()
                if (emptied > 0) Log.i(TAG, "syncManagedFiles: emptied $emptied agent-trash buckets")
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun startWebServerIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Do not race a staged restore install.
            bootRestoreGate.await()
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.webServerEnabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@AxonApp,
                            android.Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: notification permission not granted, skipping")
                        return@launch
                    }
                    // Android 17 (API 37) requires ACCESS_LOCAL_NETWORK to bind to LAN
                    // interfaces. localhost-only mode does not need it because traffic stays
                    // within the app's UID. Cherry-picked from upstream 80186f5d.
                    if (Build.VERSION.SDK_INT >= 37 &&
                        !settings.webServerLocalhostOnly &&
                        ContextCompat.checkSelfPermission(
                            this@AxonApp,
                            android.Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        Log.w(TAG, "startWebServerIfEnabled: local network permission not granted, skipping")
                        return@launch
                    }
                    val intent = Intent(this@AxonApp, WebServerService::class.java).apply {
                        action = WebServerService.ACTION_START
                        putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                        putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
                    }
                    startForegroundService(intent)
                }
            }.onFailure {
                Log.e(TAG, "startWebServerIfEnabled failed", it)
            }
        }
    }

    /**
     * Fetches models.dev metadata when the disk cache is older than 7 days (or empty) and
     * the user has auto-refresh enabled. Best-effort: failures keep the previous snapshot.
     */
    private fun refreshModelMetadataIfStale() {
        // S11 - a network fetch (its client allows 2 minutes): on its own launch, never in the
        // launch-sweep queue, where a bad network held every sweep after it.
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (!settings.modelMetadataAutoRefresh) return@runCatching
                val store = get<ModelMetadataStore>()
                if (store.isStale()) {
                    store.refresh(settings.providers.map { it.name })
                }
            }.onFailure {
                Log.w(TAG, "refreshModelMetadataIfStale failed", it)
            }
        }
    }

    /**
     * S11 - (re-)arms the local auto snapshot when the user enabled it. It no longer builds the
     * backup zip at launch, next to the chat loading: AutoSnapshotWorker takes it once the interval
     * elapsed and the phone is charging, or two days later without the charger
     * (AutoSnapshotRunner.scheduleNext). The stamp only advances on success, so a failed or
     * missed snapshot is due again at the next arming.
     */
    private fun armAutoSnapshot() {
        sweep {
            runCatching {
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                me.rerere.rikkahub.data.sync.AutoSnapshotRunner.scheduleNext(
                    context = this@AxonApp,
                    enabled = settings.autoSnapshotEnabled,
                    lastRunAtEpochMs = settings.autoSnapshotLastRunAt,
                    intervalDays = settings.autoSnapshotIntervalDays,
                )
            }.onFailure {
                Log.w(TAG, "arming the auto snapshot failed", it)
            }
        }
    }

    /**
     * Phase 8 - schedule/cancel the commitment nudge worker from the current toggle. The
     * worker re-checks the toggle at run time; this only keeps the periodic registration in
     * sync so a disabled setting never wakes the device.
     */
    /**
     * Rooms' morning standups: the hourly check is armed while some room has one set and
     * cancelled when none has, so it never wakes the phone for nothing. Switching a standup on
     * arms it at once (ChatVM); switching the last one off takes effect at the next start.
     */
    private fun startRoomStandupWorker() {
        get<AppScope>().launch(Dispatchers.IO) {
            bootRestoreGate.await()
            try {
                if (get<ConversationRepository>().anyRoomStandup()) {
                    me.rerere.rikkahub.service.RoomStandupWorker.schedule(this@AxonApp)
                } else {
                    me.rerere.rikkahub.service.RoomStandupWorker.cancel(this@AxonApp)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "startRoomStandupWorker failed", e)
            }
        }
    }

    private fun startCommitmentNudgeWorkerIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            // Do not race a staged restore install.
            bootRestoreGate.await()
            // Always scheduled: armed calendar cues ride this pass even with nudges off; the
            // worker checks the nudge toggle itself.
            runCatching {
                me.rerere.rikkahub.service.CommitmentNudgeWorker.schedule(this@AxonApp)
            }.onFailure {
                Log.e(TAG, "startCommitmentNudgeWorkerIfEnabled failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)

        // The phone-side prompt for destructive web actions needs
        // a HIGH-importance channel: a muted/LOW prompt could silently time out and the
        // browser request would fail unconfirmed (fail closed, but bad UX).
        val webConfirmationChannel = NotificationChannelCompat
            .Builder(WEB_CONFIRMATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName(getString(R.string.notification_channel_web_confirmation))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(webConfirmationChannel)
        // 2026-10-10 program Phase 4 - ongoing workflow-recorder session notification.
        val screenRecorderChannel = NotificationChannelCompat
            .Builder(SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName("Workflow recorder")
            .build()
        notificationManager.createNotificationChannel(screenRecorderChannel)
        // A detached Termux job finished (ExecDoneReceiver).
        val execJobsChannel = NotificationChannelCompat
            .Builder(me.rerere.rikkahub.service.EXEC_JOBS_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(getString(R.string.exec_job_channel))
            .build()
        notificationManager.createNotificationChannel(execJobsChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

/**
 * The app-lifetime scope. The parameters are for the chat-engine test rig, which records uncaught
 * failures instead of only logging them; production uses the defaults.
 */
class AppScope(
    dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main,
    onUncaught: (Throwable) -> Unit = { e -> Log.e(TAG, "AppScope exception", e) },
) : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + dispatcher
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e -> onUncaught(e) }
)

/**
 * Spilled tool outputs live for 30 days, then retire. Long enough that history inside the
 * retention window can still `cat /tool_outputs/<id>.txt`; short enough that the folder
 * cannot grow without bound.
 */
internal const val TOOL_OUTPUT_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

internal fun shouldRetireToolOutput(lastModifiedMillis: Long, nowMillis: Long): Boolean =
    lastModifiedMillis < nowMillis - TOOL_OUTPUT_RETENTION_MS
