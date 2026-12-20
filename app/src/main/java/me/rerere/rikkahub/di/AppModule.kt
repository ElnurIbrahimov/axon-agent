package me.rerere.rikkahub.di

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.AILoggingManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.ai.tools.local.CameraResultBuffer
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.ai.tools.local.InteractiveToolStreamer
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.notifications.NotificationListenerPreferences
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.bind
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    // The single explicit logging configuration, built once from
    // the build type at the composition root. Callers that need the value inject this
    // instead of reading BuildConfig.DEBUG in their own module.
    single {
        me.rerere.common.android.LoggingConfig(
            debugLoggingEnabled = me.rerere.rikkahub.BuildConfig.DEBUG,
        )
    }

    single {
        AppEventBus()
    }

    single { CameraResultBuffer() }
    single { BiometricResultBuffer() }
    // Phase 25 — NFC reader-mode + SAF directory-picker Activity bridges, and the SAF
    // tree-grant store backing the ExternalStorage tools.
    single { me.rerere.rikkahub.data.ai.tools.local.NfcResultBuffer() }
    single { me.rerere.rikkahub.data.ai.tools.local.SafPickerResultBuffer() }
    single { me.rerere.rikkahub.data.storage.StorageVolumeGrantStore(get()) }

    single { me.rerere.rikkahub.data.pins.PinMac() }
    single {
        me.rerere.rikkahub.data.pins.PinnedGrantRepository(
            get(),
            get(),
            wipeMarker = java.io.File(get<android.content.Context>().noBackupFilesDir, me.rerere.rikkahub.data.pins.PINS_WIPE_MARKER),
        )
    }
    single { ScheduledJobRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().scheduledJobDao(), get<me.rerere.rikkahub.data.db.AppDatabase>().pinnedGrantDao()) }
    single { me.rerere.rikkahub.data.repository.ScheduledJobRunRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().scheduledJobRunDao()) }
    single { me.rerere.rikkahub.service.DirectModeActionRunner(get()) }
    single {
        CronJobScheduler(
            get(),
            get(),
            // The loaded settings, not settingsFlow.value: right after a cold start that is still
            // the placeholder, which reads as "not paused" and armed fires straight through a pause.
            pauseUntilProvider = {
                get<me.rerere.rikkahub.data.datastore.SettingsStore>()
                    .settingsFlowRaw.first().automationsPausedUntilMs
            },
            quietHoursProvider = {
                val settings = get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlowRaw.first()
                val start = settings.automationQuietStartHour
                val end = settings.automationQuietEndHour
                if (start != null && end != null) start to end else null
            },
        )
    }
    single { SshHostRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().sshHostDao()) }
    single { TelegramChatRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().telegramChatDao()) }
    single { TelegramBotPreferences(get()) }
    single { me.rerere.rikkahub.browser.BrowserPreferences(get()) }
    single { me.rerere.rikkahub.data.preferences.TermuxPreferences(get()) }
    // Pass 3: Telegram-bound screenshot streamer for headless browser mode. Bound to the
    // [BrowserScreenshotStreamer] interface so [BrowserController.streamScreenshotIfHeadless]
    // can resolve it lazily via Koin without taking a constructor dep — avoids a cycle
    // through TelegramBotClient → TelegramBotPreferences → ... → LocalTools → controller.
    single<me.rerere.rikkahub.browser.BrowserScreenshotStreamer> {
        me.rerere.rikkahub.data.telegram.TelegramBrowserScreenshotStreamer(get(), get(), get())
    }
    // Interactive-tool post-action screenshot streamer for headless mode (Telegram bot /
    // cron / sub-agent). Resolves lazily inside each interactive tool's execute lambda so
    // there's no DI cycle through LocalTools → ChatService → ... → TelegramBotClient.
    single<InteractiveToolStreamer> {
        me.rerere.rikkahub.data.telegram.TelegramInteractiveToolStreamer(get(), get(), get(), get())
    }
    single { me.rerere.rikkahub.data.preferences.ToolApprovalPreferences(get()) }
    single { me.rerere.rikkahub.data.preferences.ToolApprovalStatsStore(get()) }
    single {
        TelegramBotClient(
            tokenProvider = { runCatching { kotlinx.coroutines.runBlocking { get<TelegramBotPreferences>().current().token } }.getOrDefault("") },
            proxyConfigProvider = {
                runCatching {
                    kotlinx.coroutines.runBlocking { get<TelegramBotPreferences>().current() }
                }.getOrDefault(me.rerere.rikkahub.data.telegram.TelegramBotConfig())
            },
        )
    }
    single {
        val prefs = get<TelegramBotPreferences>()
        val client = get<TelegramBotClient>()
        val runs = get<me.rerere.rikkahub.data.db.AppDatabase>().scheduledJobRunDao()
        me.rerere.rikkahub.data.telegram.TelegramOwnerDelivery(
            config = { prefs.current() },
            send = { body -> client.sendPrepared(body) },
            sentSince = { runs.countDeliveredSince(it) },
        )
    }
    // Phase 24 — Telegram long-poll stall tracker. Shared singleton: TelegramBotService's
    // poll loop calls markUpdate() on every getUpdates; the in-service stall checker and
    // DoctorChecks read it. No cross-dependencies, so no DI-cycle risk.
    single { me.rerere.rikkahub.data.telegram.TelegramPollStallTracker() }
    single { NotificationListenerPreferences(get()) }
    // v65 - the 3-day notification history (the listener writes it, list_recent_notifications reads it).
    single {
        val prefs = get<NotificationListenerPreferences>()
        me.rerere.rikkahub.data.notifications.NotificationHistoryStore(get()) { prefs.current().historyLeftOut }
    }

    // Phase 13: External Automation Intent API
    single { me.rerere.rikkahub.automation.ExternalAutomationConfig(get()) }
    single {
        me.rerere.rikkahub.automation.ExternalAutomationDispatcher(
            context = get(),
            config = get(),
            chatService = get(),
            conversationRepo = get(),
            settingsStore = get(),
            appScope = get(),
            // Phase 24 — unified AgentRun ledger writer.
            agentRunRepo = get(),
            jobRunner = get(),
        )
    }
    single {
        val scheduler = get<CronJobScheduler>()
        val settingsStore = get<me.rerere.rikkahub.data.datastore.SettingsStore>()
        me.rerere.rikkahub.automation.ExternalJobRunner(
            jobs = get(),
            // "Pause automations" holds RUN_JOB too (a manual fire skips it in the worker).
            paused = { me.rerere.rikkahub.service.automationsPaused(settingsStore.settingsFlowRaw.first()) },
        ) { jobId -> scheduler.triggerNow(jobId) }
    }

    // Phase 14: Reliability bundle
    single { me.rerere.rikkahub.reliability.GitHubReleaseChecker(get()) }
    single { me.rerere.rikkahub.reliability.BugReportBuilder(get()) }

    // Phase 11: Sub-agents
    single { me.rerere.rikkahub.subagent.SubAgentRegistry() }
    single {
        me.rerere.rikkahub.subagent.SubAgentEngine(
            registry = get(),
            // chatService is resolved lazily inside SubAgentEngine to break the
            // ChatService→LocalTools→SubAgentEngine→ChatService cycle. See SubAgentEngine kdoc.
            conversationRepo = get(),
            settingsStore = get(),
            appScope = get(),
            // Phase 24 — unified AgentRun ledger writer. No DI cycle: AgentRunRepository
            // depends only on its DAO.
            agentRunRepo = get(),
        )
    }

    // Phase 16: Skill URL-import
    single {
        me.rerere.rikkahub.skills.SkillUrlImporter(
            skillManager = get<me.rerere.rikkahub.data.files.SkillManager>(),
        )
    }

    // Wire-up round: remote skills catalog fetcher (https-only, capped, redirect-guarded).
    single {
        me.rerere.rikkahub.skills.RemoteSkillCatalogFetcher()
    }

    // Phase 19B: Skill isolation tester. Eager construction is safe here — ChatService
    // doesn't reach back into SkillTestRunner anywhere, so no DI cycle.
    single {
        me.rerere.rikkahub.skills.SkillTestRunner(
            chatService = get(),
            skillManager = get(),
            conversationRepo = get(),
            settingsStore = get(),
        )
    }

    // Forge round - skill foundry orchestrator (nightly + manual passes). No DI cycle:
    // the engine only talks to ChatService/ConversationRepository/SkillManager/ledger.
    single {
        me.rerere.rikkahub.data.forge.ForgeEngine(
            chatService = get(),
            conversationRepo = get(),
            settingsStore = get(),
            skillManager = get(),
            agentRunRepo = get(),
            providerManager = get(),
        )
    }

    // The offline document engine (make_document / make_slides / make_spreadsheet, Save as PDF).
    single { me.rerere.rikkahub.data.documents.DocEngine(get()) } bind me.rerere.rikkahub.data.documents.DocumentRenderer::class
    // Phase 18: JS skills (run_js + secrets store)
    single { me.rerere.rikkahub.skills.js.JsSkillRunner(get()) }
    single { me.rerere.rikkahub.skills.js.SkillSecretsStore(get()) }
    single { me.rerere.rikkahub.data.datastore.secure.HttpKeyStore(get<android.content.Context>()) }
    // Settings › Email: one IMAP account, its app password sealed with the Keystore.
    single { me.rerere.rikkahub.data.email.EmailAccountStore(get<android.content.Context>()) }

    // Phase 12: Workflows
    single {
        me.rerere.rikkahub.workflow.repository.WorkflowRepository(
            workflowDao = get<me.rerere.rikkahub.data.db.AppDatabase>().workflowDao(),
            workflowRunDao = get<me.rerere.rikkahub.data.db.AppDatabase>().workflowRunDao(),
        )
    }
    single { me.rerere.rikkahub.workflow.condition.ContextProvider(get()) }
    single { me.rerere.rikkahub.workflow.execution.WorkflowActionRunner() }
    single {
        val koin = getKoin()
        val noHold: () -> Unit = {}
        me.rerere.rikkahub.workflow.execution.WorkflowEngine(
            repository = get(),
            settingsStore = get(),
            contextProvider = get(),
            actionRunner = get(),
            // A run holds the chat's foreground notice while its steps go on, so the system does
            // not cut it off in the background. While the Telegram bot runs, its own foreground
            // service already keeps the app alive. ChatService is resolved at run time: it
            // reaches this engine through LocalTools.
            holdForeground = {
                if (me.rerere.rikkahub.service.TelegramBotService.isRunning) {
                    noHold
                } else {
                    koin.get<ChatService>().foregroundWorkTracker.acquire()
                }
            },
        ).also { engine ->
            // Bridge for the repo to notify the engine on delete so the engine's per-workflow
            // lock map doesn't leak. Lazy because both singletons have to exist first.
            get<me.rerere.rikkahub.workflow.repository.WorkflowRepository>().bindEngine(engine)
        }
    }
    single {
        me.rerere.rikkahub.workflow.trigger.TriggerRegistry(
            context = get(),
            appScope = get(),
            workflowRepository = get(),
            settingsStore = get(),
            providerManager = get(),
        )
    }

    single {
        LocalTools(
            context = get(),
            eventBus = get(),
            cameraResultBuffer = get(),
            biometricResultBuffer = get(),
            scheduledJobRepository = get(),
            scheduledJobRunRepository = get(),
            cronJobScheduler = get(),
            settingsStore = get(),
            providerManager = get(),
            filesManager = get(),
            genMediaRepository = get(),
            videoGenRepository = get(),
            sshHostRepository = get(),
            telegramBotPreferences = get(),
            telegramBotClient = get(),
            notificationListenerPreferences = get(),
            mcpManager = get(),
            externalAutomationConfig = get(),
            gitHubReleaseChecker = get(),
            bugReportBuilder = get(),
            subAgentEngine = get(),
            subAgentRegistry = get(),
            conversationRepo = get(),
            workflowRepository = get(),
            workflowEngine = get(),
            skillUrlImporter = get(),
            skillManager = get(),
            jsSkillRunner = get(),
            skillSecretsStore = get(),
            browserPreferences = get(),
            termuxPreferences = get(),
            interactiveToolStreamer = get(),
            nfcResultBuffer = get(),
            safPickerResultBuffer = get(),
            storageVolumeGrantStore = get(),
            okHttpClient = get(),
            httpKeyStore = get(),
            notificationHistory = get(),
            emailAccountStore = get(),
            documentRenderer = get(),
            ttsManager = get(),
            mediaLedger = get(),
        )
    } bind me.rerere.rikkahub.data.ai.tools.LocalToolSource::class

    single {
        UpdateChecker(
            client = get(),
            appScope = get(),
        )
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    // SOTA round C - streaming voice: one shared playback queue for the UI TTS state and
    // any service-side speaker (sentence streaming).
    single {
        me.rerere.tts.controller.TtsController(get(), get())
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        AILoggingManager(get(), get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get())
    }

    // Phase 22A: Local-LLM on-device providers
    single { me.rerere.locallm.LocalRuntimePreferences(get()) }
    single {
        me.rerere.locallm.litert.LiteRtRuntime(
            context = get(),
            // A LiteRT engine about to load reads the free memory: llama.cpp's idle model is the
            // app's own and goes first.
            beforeEngineLoad = { get<me.rerere.llamacpp.LlamaCppProvider>().releaseForOtherEngine() },
        )
    }
    single {
        me.rerere.llamacpp.LlamaCppRuntime(
            promptStarts = me.rerere.llamacpp.PromptStarts(me.rerere.llamacpp.PromptStarts.folderIn(get<android.content.Context>().filesDir)),
        )
    }
    // One provider: chats reach it through ProviderManager, and the llama.cpp settings tile's
    // speed test and model cards call it directly, so both go through its one load lock.
    single { me.rerere.llamacpp.LlamaCppProvider(context = get(), runtime = get(), prefs = get()) }

    single {
        ChatToolFactory(
            mcpManager = get(),
        )
    }

    single {
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            memoryRepository = get(),
            generationLoop = get(),
            translationHandler = get(),
            templateTransformer = get(),
            providerManager = get(),
            localTools = get(),
            chatToolFactory = get(),
            mcpManager = get(),
            filesManager = get(),
            skillManager = get(),
            toolApprovalPreferences = get(),
            toolApprovalStats = get(),
            workspaceRepository = get(),
            folderRepository = get(),
            subAgentRegistry = get(),
            okHttpClient = get(),
            researchRunDao = get(),
            agentRunRepository = get(),
            companionPreferences = get(),
            commitmentStore = get(),
            journalStore = get(),
            queuedInputStore = get(),
            researchCheckpoints = get(),
        )
    }

    single {
        me.rerere.rikkahub.service.AssistantDeletion(
            context = get(),
            settingsStore = get(),
            chatService = get(),
            memoryRepository = get(),
            filesManager = get(),
        )
    }

    // ONE session list for the web server and the settings screen. Each used to build its own,
    // and the server's cached copy never saw a revoke from the phone (it even wrote the revoked
    // session back to disk on its next touch).
    single {
        me.rerere.rikkahub.web.WebSessions(
            java.io.File(get<android.content.Context>().filesDir, me.rerere.rikkahub.web.WebSessions.FILE_NAME)
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get(),
            webSessions = get(),
            roomTaskStore = get(),
        )
    }

    single {
        me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks(
            context = get(),
            settingsStore = get(),
            telegramPrefs = get(),
            workflowRepository = get(),
            scheduledJobRepository = get(),
            scheduledJobRunRepository = get(),
            conversationRepository = get(),
            genMediaRepository = get(),
            providerTelemetry = get(),
            // Pass 3: surface the browser write-tools-enabled INFO row + profile-dir AutoFix.
            browserPreferences = get(),
            // Phase 25: surface the SAF granted-directories live count.
            storageVolumeGrantStore = get(),
            // LiteRT accelerator status row in the Doctor: shows the persisted backend
            // decision so a silent GPU -> CPU fallback is visible.
            localRuntimePreferences = get(),
            // Doctor refresh: skills.* and service.mcp_servers rows.
            skillManager = get(),
            mcpManager = get(),
            // Agent activity: maint.agent_runs row (ledger in-flight + today counts).
            agentRunRepository = get(),
            // llama.cpp rows: the build, the CPU features, the fast cores.
            llamaCppRuntime = get(),
            // S5: the Telegram row reads the poll loop's answers, not only the service flag.
            telegramPollStall = get(),
        )
    }
}
