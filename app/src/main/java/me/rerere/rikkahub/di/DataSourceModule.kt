package me.rerere.rikkahub.di

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.pebbletemplates.pebble.PebbleEngine
import me.rerere.rikkahub.AxonApp
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.ai.agent.ports.TurnTelemetry
import me.rerere.ai.provider.ProviderManager
import me.rerere.common.http.AcceptLanguageBuilder
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.AIRequestInterceptor
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.transformers.AssistantTemplateLoader
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.telemetry.ProviderTelemetryStore
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.api.HuggingFaceAPI
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexCredentialStore
import me.rerere.rikkahub.data.codex.CodexOAuthManager
import me.rerere.rikkahub.data.codex.CodexProvider
import me.rerere.rikkahub.data.grok.GrokAccountRepository
import me.rerere.rikkahub.data.grok.GrokCredentialStore
import me.rerere.rikkahub.data.grok.GrokOAuthManager
import me.rerere.rikkahub.data.gemini.GeminiAccountRepository
import me.rerere.rikkahub.data.gemini.GeminiCredentialStore
import me.rerere.rikkahub.data.gemini.GeminiOAuthManager
import me.rerere.rikkahub.data.gemini.GeminiProvider
import me.rerere.rikkahub.data.grok.GrokProvider
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.metadata.ModelMetadataSource
import me.rerere.rikkahub.data.ai.metadata.ModelsDevClient
import me.rerere.rikkahub.data.ai.metadata.ModelMetadataStore
import me.rerere.rikkahub.data.ai.metadata.withRefreshedModelPrices
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpTelemetryStore
import me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.network.SettingsProxySelector
import me.rerere.rikkahub.data.network.SettingsProxyAuthenticator
import me.rerere.rikkahub.data.network.SettingsSocks5Authenticator
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.skills.asSaver
import me.rerere.search.SearchService
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.data.ai.net.FilledSecrets
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.dsl.module
import org.koin.core.qualifier.named
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

val dataSourceModule = module {
    // The generation loop's resource strings come through
    // a port; this binding keeps :app's R lookups out of the loop.
    single<AgentStrings> { me.rerere.rikkahub.data.ai.AppAgentStrings(get()) }
    single<ConversationHistory> { me.rerere.rikkahub.data.ai.AppConversationHistory(get()) }
    single<TurnTelemetry> { me.rerere.rikkahub.data.ai.AppTurnTelemetry(get()) }
    single<me.rerere.ai.agent.ports.ToolTracer> { me.rerere.rikkahub.data.ai.AppToolTracer(get()) }
    single<me.rerere.ai.agent.ports.AgentLogSink> { me.rerere.rikkahub.data.ai.AppAgentLogSink(get()) }
    // Memory plan 4.2 - beliefDao and the settings serve the self-model (the stable prefix).
    single<me.rerere.ai.agent.ports.AgentMemory> { me.rerere.rikkahub.data.ai.AppAgentMemory(get(), get(), get(), beliefDao = get(), settings = get<SettingsStore>().settingsFlow) }

    single {
        SettingsStore(context = get(), scope = get())
    }

    // 2026-10-29 P4 - the execution job ledger (file-backed; see ExecJobStore for why not Room).
    single { me.rerere.rikkahub.data.ai.exec.ExecJobStore(context = get()) }

    single {
        val context: Context = get()
        // The staged restore RENAMES databases/rikka_hub.db. Room opened
        // before that swap keeps the old inode: reads return pre-restore data after a "restore
        // succeeded" toast, writes land in an unlinked file, and the still-open connection
        // recreates a -wal next to the NEW database (which the next launch then tries to recover
        // against a file it does not belong to). Every boot consumer awaits `bootRestoreGate`
        // (35 call sites); this provider is the last unguarded door and it must not be re-opened.
        // A null main looper means a JVM test host (no Android runtime): there is no restore to
        // race there, and the gate is never completed, so skip both the assertion and the wait.
        val mainLooper = android.os.Looper.getMainLooper()
        if (mainLooper != null) {
            if (BuildConfig.DEBUG) {
                check(android.os.Looper.myLooper() != mainLooper) {
                    "AppDatabase resolved on the main thread: it waits for the staged-restore gate. " +
                        "Await bootRestoreGate before touching a repository from main."
                }
            }
            // No time limit: opening while a big restore or the pre-update safety copy is still
            // running could lose that session's writes or damage his chats file. AxonApp completes
            // the gate in a finally on every outcome, so the wait always ends.
            kotlinx.coroutines.runBlocking {
                me.rerere.rikkahub.bootRestoreGate.await()
            }
        }
        AppDatabaseFactory.create(context)
    }

    single {
        AssistantTemplateLoader(settingsStore = get())
    }

    single {
        PebbleEngine.Builder()
            .loader(get<AssistantTemplateLoader>())
            .defaultLocale(Locale.getDefault())
            .autoEscaping(false)
            .build()
    }

    single { TemplateTransformer(engine = get(), settingsStore = get()) }

    single {
        get<AppDatabase>().conversationDao()
    }

    single {
        get<AppDatabase>().conversationCompactionDao()
    }

    single {
        get<AppDatabase>().memoryDao()
    }

    // Parked cron approvals (awaiting_approval park/resume).
    single {
        get<AppDatabase>().cronApprovalDao()
    }

    single {
        get<AppDatabase>().genMediaDao()
    }

    single {
        get<AppDatabase>().videoGenTaskDao()
    }

    // Deep-research round: deepened report persistence (v35) so a deep_research run
    // survives process death and chat cards can re-open it by run id.
    single {
        get<AppDatabase>().researchRunDao()
    }

    // v61 - background deep runs resume from their checkpoint after a system stop.
    single {
        get<AppDatabase>().researchCheckpointDao()
    }

    single {
        me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore(get())
    }

    // E12: what the chat's research cards use (they no longer inject the DAO).
    single { me.rerere.rikkahub.service.ResearchRuns(get(), get()) }

    single {
        me.rerere.rikkahub.data.companion.CompanionPreferences(get())
    }

    single {
        me.rerere.rikkahub.data.chat.ChatDraftStore(get())
    }

    single {
        me.rerere.rikkahub.service.QueuedInputStore(get())
    }

    single {
        me.rerere.rikkahub.data.chat.ReadingSpotStore(get())
    }

    single {
        me.rerere.rikkahub.data.chat.RoomSeenStore(get())
    }

    single {
        me.rerere.rikkahub.service.bubble.ReplyBubbleController(get(), get(), get(), get())
    }

    single {
        get<AppDatabase>().messageNodeDao()
    }

    // SOTA round - v37 derived-cache DAOs (must be provided or the Koin graph crashes at
    // startup: MessageEmbeddingService resolves MessageEmbeddingDao, telemetry store the
    // other; caught before release because nothing else exercised the graph).
    single {
        get<AppDatabase>().messageEmbeddingDao()
    }

    single {
        get<AppDatabase>().providerTelemetryDao()
    }

    single {
        get<AppDatabase>().managedFileDao()
    }

    single {
        get<AppDatabase>().favoriteDao()
    }

    single {
        get<AppDatabase>().artifactDao()
    }

    single {
        get<AppDatabase>().commitmentDao()
    }

    single {
        // Memory plan 2.2 - closing a commitment is a say-do event as it happens.
        // Memory plan 3.3 - cues ride on commitments. Intentions reads this store too, so it is handed
        // over as a provider: resolved at the first attach, never while this single is being built.
        me.rerere.rikkahub.data.commitments.CommitmentStore(get(), behaviorDao = get<me.rerere.rikkahub.data.db.dao.BehaviorDao>(),
            intentions = { get<me.rerere.rikkahub.data.intentions.Intentions>() },
            cueDao = get<me.rerere.rikkahub.data.db.dao.IntentionCueDao>(),
            cueTargets = get<me.rerere.rikkahub.data.commitments.CueTargets>(),
            // T2 - a to-do with a due time rings at that time.
            dueAlarms = me.rerere.rikkahub.service.CommitmentDueAlarms(get<Context>()),
        )
    }

    // Memory plan 3.3 - the apps and known places a cue can point at.
    single {
        val context = get<Context>()
        me.rerere.rikkahub.data.commitments.CueTargets(
            launchable = { me.rerere.rikkahub.data.commitments.launchableApps(context) },
            phoneLogDao = get<me.rerere.rikkahub.data.db.dao.PhoneLogDao>(),
        )
    }

    // Phase 4 - the decision journal and day episodes (files/journal, backed up).
    single {
        me.rerere.rikkahub.data.ai.memory.JournalStore(
            java.io.File(get<Context>().filesDir, me.rerere.rikkahub.data.files.FileFolders.JOURNAL),
        )
    }

    // The room work board.
    single {
        get<AppDatabase>().roomTaskDao()
    }

    // v62 - a room's claims list.
    single {
        get<AppDatabase>().roomClaimDao()
    }

    single {
        me.rerere.rikkahub.room.RoomClaimStore(get())
    }

    // v63 - the memory upgrade's side tables.
    single { get<AppDatabase>().beliefDao() }
    single { get<AppDatabase>().behaviorDao() }
    single { get<AppDatabase>().forecastDao() }
    single { get<AppDatabase>().intentionCueDao() }
    single { get<AppDatabase>().phoneLogDao() }

    // v65 - pinned approvals, the notification history, the media spending ledger.
    single { get<AppDatabase>().pinnedGrantDao() }
    single { get<AppDatabase>().notificationHistoryDao() }
    single { get<AppDatabase>().mediaLedgerDao() }
    // X10: paid media by day and his daily caps; today's counts are read once for the approval card.
    single {
        me.rerere.rikkahub.data.ai.media.MediaLedger(get(), get())
            .also { ledger -> ledger.startRefresh(get<AppScope>()) }
    }

    // Memory plan 2.2 - say-do: what he does next to what he says.
    single {
        me.rerere.rikkahub.data.ai.memory.saydo.SayDoMiner(
            context = get(),
            conversationDao = get(),
            nodeDao = get(),
            behaviorDao = get(),
            commitmentDao = get(),
        )
    }
    single { me.rerere.rikkahub.data.ai.memory.saydo.BehaviorBeliefs(behaviorDao = get(), memoryRepository = get()) }
    single { me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestions(context = get(), memoryRepository = get()) }

    // Memory plan 2.3 - the Surprise Loop's "Last night" card (the night steps build the rest).
    single { me.rerere.rikkahub.data.ai.memory.surprise.LastNight(forecastDao = get()) }

    // Memory plan 4.1 - Axon's known failure modes with the owner: files/journal/lessons.json, in
    // the journal folder because backups carry it (files/memory is not archived).
    single {
        val conversations = get<me.rerere.rikkahub.data.repository.ConversationRepository>()
        val settingsStore = get<SettingsStore>()
        me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes(
            behaviorDao = get(),
            forecastDao = get(),
            beliefDao = get(),
            memoryDao = get(),
            file = java.io.File(
                java.io.File(get<Context>().filesDir, me.rerere.rikkahub.data.files.FileFolders.JOURNAL),
                me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes.FILE_NAME,
            ),
            judge = me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith(settingsStore, get(), source = "lessons"),
            recentChats = {
                conversations.getRecentConversationsAll(
                    me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes.CHAT_LIMIT,
                    ownOnly = true,
                )
            },
            modelNames = {
                me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow).providers
                    .flatMap { it.models }
                    .associate { it.id.toString() to it.modelId }
            },
        )
    }

    // Memory plan 4.2 - the self-model, rebuilt by the night step from habits, lessons and weak areas.
    single {
        val failureModes = get<me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes>()
        me.rerere.rikkahub.data.ai.memory.selfmodel.SelfModelBuilder(
            beliefDao = get(),
            memoryRepository = get(),
            forecastDao = get(),
            lessons = { failureModes.current() },
        )
    }

    // Memory plan 4.3 - a habit Axon is sure of becomes a skill proposal on the Forge page (never installed).
    single {
        val skills = get<me.rerere.rikkahub.data.files.SkillManager>()
        me.rerere.rikkahub.data.ai.memory.selfmodel.HabitPromotion(
            beliefDao = get(),
            memoryDao = get(),
            filesRoot = get<Context>().filesDir,
            skillNames = { skills.listSkills().map { it.name }.toSet() },
            ask = me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith(get(), get(), source = "habit_promotion"),
        )
    }

    // Memory plan 4.4 - the KnowsYou page's view of the self-model and the lessons.
    single<me.rerere.rikkahub.ui.pages.knows.KnowsYouSelfModel> {
        me.rerere.rikkahub.ui.pages.knows.AppKnowsYouSelfModel(settingsStore = get(), builder = get(), failureModes = get())
    }

    // Memory plan 3.1/3.2 - cue-fired intentions: the cue store (with its OS registrations) and the
    // reminder it posts when a cue matches.
    single {
        me.rerere.rikkahub.data.intentions.Intentions(
            dao = get(),
            commitments = get(),
            registrar = me.rerere.rikkahub.data.intentions.AndroidCueRegistrar(context = get(), places = get()),
        )
    }
    single {
        me.rerere.rikkahub.data.intentions.IntentionFirer(context = get(), intentions = get(), settingsStore = get())
    }

    // Memory plan 3.4 - his ideas (the repository's own instance) and their revival by research.
    // The watcher is bound so an idea that leaves "parked" or is deleted stops its weekly watch.
    single<me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory> {
        val repo = get<me.rerere.rikkahub.data.repository.MemoryRepository>()
        (repo.ideas ?: me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory(beliefDao = get(), memoryRepository = repo))
            .also { it.bindWatcher(get()) }
    }
    single<me.rerere.rikkahub.data.ai.memory.ideas.IdeaWatcher> {
        me.rerere.rikkahub.data.ai.memory.ideas.ResearchIdeaWatcher(context = get(), settingsStore = get())
    }
    single {
        me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevival(
            beliefDao = get(),
            ideas = get(),
            watcher = get(),
            judge = me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith(get(), get(), source = "idea_revival"),
        )
    }

    // Cost of model calls made outside a chat turn.
    single {
        get<AppDatabase>().backgroundUsageDao()
    }
    single {
        me.rerere.rikkahub.data.usage.BackgroundUsageLedger(get())
    }

    single {
        me.rerere.rikkahub.room.RoomTaskStore(get())
    }

    single {
        get<AppDatabase>().workspaceDao()
    }

    single {
        get<AppDatabase>().folderDao()
    }

    single {
        MessageFtsManager(get())
    }

    // Phase 24 — unified AgentRun ledger. DAO + the single shared writer/reader + the
    // boot-recovery sweep. AgentRunRepository has no cross-dependencies (only the DAO), so
    // there is no DI-cycle risk here.
    single { get<AppDatabase>().agentRunDao() }

    // Timeline jobs source (TimelineSources.jobs) resolves this DAO through Koin -
    // it used to be created inline only (AppModule), so opening the Timeline crashed
    // with NoDefinitionFoundException on a real device.
    single { get<AppDatabase>().scheduledJobRunDao() }

    // Same class as above: ScheduledJobRepository's DAO was only ever created inline
    // (AppModule); registering it makes the type resolvable for the DI graph check.
    single { get<AppDatabase>().scheduledJobDao() }
    single { get<AppDatabase>().sshHostDao() }
    single { get<AppDatabase>().telegramChatDao() }
    single { get<AppDatabase>().workflowDao() }
    single { get<AppDatabase>().workflowRunDao() }

    // DI-graph alias: SkillUrlImporter's primary constructor consumes the narrow
    // SkillSaver interface while the graph provides SkillManager; the alias keeps the
    // type resolvable (the production definition uses the SkillManager convenience ctor).
    single<me.rerere.rikkahub.skills.SkillSaver> { get<me.rerere.rikkahub.data.files.SkillManager>().asSaver() }
    single { AgentRunRepository(get()) }
    single {
        AgentRunBootRecovery(
            context = get(),
            repository = get(),
            researchRunDao = get(),
            // The process start, not this lazy singleton's construction time.
            processStartMs = (get<Context>().applicationContext as AxonApp).processStartMs,
        )
    }

    single {
        val context: Context = get()
        McpTelemetryStore(
            file = java.io.File(context.filesDir, "mcp/telemetry.json"),
            onError = { message, throwable ->
                android.util.Log.w("McpTelemetry", message, throwable)
            },
        )
    }
    single { McpManager(settingsStore = get(), appScope = get(), filesManager = get(), telemetry = get()) }
    // McpServerDetailPage injects the registry for resources/prompts.
    // It lives inside McpManager; bind the shared instance so koinInject<McpSessionRegistry>()
    // resolves instead of crashing the screen with NoDefinitionFoundException.
    single { get<McpManager>().sessionRegistry }

    // Live model metadata (models.dev): one client, one disk-cached store. Refresh is
    // triggered on demand (settings section) and opportunistically when stale on app open.
    // Full-protocol follow-up - consumers inject the INTERFACE seam; Koin binds
    // only the declared type, so this must name ModelMetadataSource explicitly
    // (Settings -> Model crashed with NoDefinitionFound before this).
    // Built on the shared client so the refresh follows the in-app proxy; the api.json is several
    // MB, so a minute between bytes and two for the whole call.
    single<ModelMetadataSource> {
        ModelsDevClient(
            get<OkHttpClient>().newBuilder()
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(2, TimeUnit.MINUTES)
                .build()
        )
    }
    single {
        val context: Context = get()
        val settingsStore: SettingsStore = get()
        ModelMetadataStore(
            client = get(),
            file = java.io.File(context.filesDir, "model_metadata.json"),
            onError = { message, throwable ->
                android.util.Log.w("ModelMetadata", message, throwable)
            },
            // Stored model prices follow the refreshed snapshot (see withRefreshedModelPrices).
            onRefreshed = { previous, latest ->
                settingsStore.update { settings ->
                    settings.withRefreshedModelPrices(previous, latest)
                }
            },
        )
    }

    single {
        ProviderTelemetryStore(get())
    }

    single { me.rerere.rikkahub.data.ai.telemetry.ToolExecutionTraceStore(get()) }

    single {
        GenerationLoop(
            context = get(),
            agentStrings = get(),
            providerManager = get(),
            json = get(),
            agentMemory = get(),
            conversationHistory = get(),
            agentLogSink = get(),
            systemPromptBuilder = get(),
            turnTelemetry = get(),
            toolTrace = get(),
        )
    }

    single { me.rerere.rikkahub.data.ai.SystemPromptBuilder() }

    single {
        TranslationHandler(providerManager = get())
    }

    single<OkHttpClient> {
        val settingsStore: SettingsStore = get()
        val acceptLang = AcceptLanguageBuilder.fromAndroid(get())
            .build()
        java.net.Authenticator.setDefault(SettingsSocks5Authenticator(settingsStore))
        val initialNetworkSetting = settingsStore.settingsFlow.value.networkSetting
        val appliedProxySetting = AtomicReference(
            Triple(
                initialNetworkSetting.proxyUrl,
                initialNetworkSetting.proxyUsername,
                initialNetworkSetting.proxyPassword,
            )
        )
        lateinit var client: OkHttpClient
        client = OkHttpClient.Builder()
            .proxySelector(SettingsProxySelector(settingsStore))
            .proxyAuthenticator(SettingsProxyAuthenticator(settingsStore))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            // readTimeout bounds a GAP between bytes, not a call:
            // a server that emits one keep-alive every 9 minutes held a turn open forever and
            // a silent reasoning model was killed mid-think. callTimeout bounds the whole
            // exchange, so every stream has a finite wall clock.
            .callTimeout(15, TimeUnit.MINUTES)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val networkSetting = settingsStore.settingsFlow.value.networkSetting
                val currentProxySetting = Triple(
                    networkSetting.proxyUrl,
                    networkSetting.proxyUsername,
                    networkSetting.proxyPassword,
                )
                if (appliedProxySetting.getAndSet(currentProxySetting) != currentProxySetting) {
                    client.connectionPool.evictAll()
                }

                val originalRequest = chain.request()
                val requestBuilder = originalRequest.newBuilder()
                    .addHeader(HttpHeaders.AcceptLanguage, acceptLang)

                if (originalRequest.header(HttpHeaders.UserAgent) == null) {
                    val userAgent = settingsStore.settingsFlow.value.networkSetting.userAgent
                        .trim()
                        .ifEmpty { "AxonAgent-Android/${BuildConfig.VERSION_NAME}" }
                    requestBuilder.addHeader(HttpHeaders.UserAgent, userAgent)
                }

                chain.proceed(requestBuilder.build())
            }
            .addNetworkInterceptor(me.rerere.ai.util.CrossOriginCredentialGuard)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val contentTypeHeader = request.header("Content-Type")
                if (
                    contentTypeHeader != null &&
                    contentTypeHeader.contains(";") &&
                    contentTypeHeader.substringBefore(";").trim().equals("application/json", ignoreCase = true)
                ) {
                    chain.proceed(
                        request.newBuilder()
                            .header("Content-Type", contentTypeHeader.substringBefore(";").trim())
                            .build()
                    )
                } else {
                    chain.proceed(request)
                }
            }
            .addNetworkInterceptor(RequestLoggingInterceptor())
            .addInterceptor(AIRequestInterceptor())
            .apply {
                // HEADERS-level logging prints Authorization: Bearer <api-key> to logcat.
                // Debug-only so release builds never leak provider keys to logcat.
                if (BuildConfig.DEBUG) {
                    addInterceptor(debugHttpLoggingInterceptor())
                }
            }
            .build().also { shared ->
                // Search traffic gets its own whole-call deadline. The shared
                // client's 10-minute read timeout bounds a single read gap, not a call: a
                // trickling or hung provider could hold a search - and the fallback chain
                // behind it - for the whole turn budget. callTimeout(30s) bounds the ENTIRE
                // call (DNS, connect, write, read) while proxies, headers, interceptors and
                // the connection pool stay shared with the AI client.
                SearchService.init(
                    shared.newBuilder()
                        .callTimeout(SEARCH_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .build(),
                    get(),
                )
            }
        client
    }

    // The named clients used to be bare builders: no proxy
    // selector/authenticator, no UA/Accept-Language interceptor, no request logging. The
    // Codex/Grok/Gemini family (incl. sign-in and token refresh) silently ignored the
    // in-app proxy and was unusable on proxy-only networks while every API-key provider
    // kept working. Derive from the shared client so every setting applies; distinct
    // instances keep their own connection accounting.
    single<OkHttpClient>(named("codex")) { get<OkHttpClient>().newBuilder().build() }

    single<OkHttpClient>(named("grok")) { get<OkHttpClient>().newBuilder().build() }

    single<OkHttpClient>(named("gemini")) { get<OkHttpClient>().newBuilder().build() }

    single {
        GrokAccountRepository(
            store = GrokCredentialStore(context = get(), json = get()),
            client = get(named("grok")),
            json = get(),
        )
    }

    single {
        GrokOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("grok")),
            repository = get(),
            json = get(),
        )
    }

    single {
        GeminiAccountRepository(
            store = GeminiCredentialStore(context = get(), json = get()),
            client = get(named("gemini")),
            json = get(),
        )
    }

    single {
        GeminiOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("gemini")),
            repository = get(),
        )
    }

    single {
        HuggingFaceAPI.create(get())
    }

    single {
        CodexAccountRepository(
            store = CodexCredentialStore(context = get(), json = get()),
            client = get(named("codex")),
            json = get(),
        )
    }

    single {
        CodexOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("codex")),
            repository = get(),
        )
    }

    single {
        val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore = get()
        val codexRepository: CodexAccountRepository = get()
        val json: Json = get()
        ProviderManager(client = get(), context = get()).also { pm ->
            pm.registerProvider(
                "local_litert",
                me.rerere.locallm.litert.LiteRtProvider(
                    context = get(),
                    runtime = get(),
                    prefs = get(),
                    settingsUpdater = { transform ->
                        settingsStore.update { old -> old.copy(providers = transform(old.providers)) }
                    },
                ),
            )
            pm.registerProvider("local_llamacpp", get<me.rerere.llamacpp.LlamaCppProvider>())
            pm.registerProvider(
                "codex",
                CodexProvider(
                    client = get(named("codex")),
                    repository = codexRepository,
                    json = json,
                    scope = get(),
                    // Persistent LRU + failure marks shared with the other keys.
                    keyRoulette = me.rerere.ai.util.KeyRoulette.lru(get()),
                )
            )
            pm.registerProvider(
                "grok",
                GrokProvider(
                    client = get(named("grok")),
                    repository = get<GrokAccountRepository>(),
                    json = json,
                    keyRoulette = me.rerere.ai.util.KeyRoulette.lru(get()),
                )
            )
            pm.registerProvider(
                "gemini_oauth",
                GeminiProvider(
                    client = get(named("gemini")),
                    repository = get<GeminiAccountRepository>(),
                    json = json,
                )
            )
        }
    }

    single {
        BackupManager(
            context = get(),
            database = get(),
            settingsStore = get(),
            json = get(),
            telegramPreferences = get(),
            videoGenPreferences = get(),
            httpKeyStore = get(),
            emailAccountStore = get(),
            skillSecretsStore = get(),
        )
    }

    // Daily safe backup to a phone folder; the passphrase is sealed outside Settings.
    single { me.rerere.rikkahub.data.sync.SafeBackupPassphraseStore(context = get()) }
    // Each daily backup also leaves the phone: WebDAV, S3 and his own Telegram chat.
    single {
        me.rerere.rikkahub.data.sync.SafeBackupOffPhone(
            context = get(),
            settingsStore = get(),
            backupManager = get(),
            webDavSync = get(),
            s3Sync = get(),
            telegramPreferences = get(),
            telegramClient = get(),
        )
    }
    single {
        me.rerere.rikkahub.data.sync.SafeBackupRunner(
            context = get(),
            backupManager = get(),
            settingsStore = get(),
            passphraseStore = get(),
            offPhone = get(),
        )
    }

    // Wire-up round — video generation provider settings + the :videogen module manager.
    single { me.rerere.rikkahub.videogen.VideoGenPreferences(get()) }
    // His daily media caps live in the same store (X10).
    single<me.rerere.rikkahub.data.ai.media.MediaCaps> { get<me.rerere.rikkahub.videogen.VideoGenPreferences>() }
    single { me.rerere.videogen.provider.VideoGenerationManager(client = get()) }
    single {
        me.rerere.rikkahub.videogen.VideoGenRepository(
            context = get(),
            dao = get(),
            manager = get(),
            prefs = get(),
            filesManager = get(),
            genMediaRepository = get(),
            okHttpClient = get(),
        )
    }
    single {
        me.rerere.rikkahub.data.sync.BackupBrowser(
            context = get(),
            json = get(),
            database = get(),
            conversationRepository = get(),
            settingsStore = get(),
        )
    }

    single {
        // Resolve scheduled-job names for the timeline (a closure cannot reach
        // the definition scope, so capture the repository here).
        val timelineJobRepo = get<me.rerere.rikkahub.data.repository.ScheduledJobRepository>()
        me.rerere.rikkahub.data.timeline.TimelineRepository(
            sources = me.rerere.rikkahub.data.timeline.TimelineSourceList(listOf(
                me.rerere.rikkahub.data.timeline.TimelineSources.conversations(get()),
                me.rerere.rikkahub.data.timeline.TimelineSources.memories(get()),
                me.rerere.rikkahub.data.timeline.TimelineSources.artifacts(get()),
                me.rerere.rikkahub.data.timeline.TimelineSources.research(get()),
                me.rerere.rikkahub.data.timeline.TimelineSources.runs(get()),
                me.rerere.rikkahub.data.timeline.TimelineSources.jobs(get()) { jobId ->
                    runCatching { timelineJobRepo.getById(jobId)?.name }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                },
            )),
        )
    }

    single {
        WebDavSync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
            passphraseStore = get(),
        )
    }

    single<HttpClient> {
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(20, TimeUnit.SECONDS)
                    readTimeout(10, TimeUnit.MINUTES)
                    writeTimeout(120, TimeUnit.SECONDS)
                    followSslRedirects(true)
                    followRedirects(true)
                    retryOnConnectionFailure(true)
                }
            }
        }
    }

    single {
        S3Sync(
            backupManager = get(),
            context = get(),
            httpClient = get(),
            passphraseStore = get(),
        )
    }
}

/** Whole-call deadline for search traffic; the AI client keeps its streaming timeouts. */
private const val SEARCH_CALL_TIMEOUT_SECONDS = 30L

/**
 * Debug-build request log: headers, with every credential the providers use redacted, so a
 * debug logcat (or a shared log capture) never carries keys or sign-in tokens. A request that
 * carries web_fetch's filled `{{key:NAME}}` values (the [FilledSecrets] tag) is not printed at
 * all: those values sit under any header or query name, which no fixed redact list can know.
 */
internal fun debugHttpLoggingInterceptor(
    logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT,
): Interceptor {
    val headers = HttpLoggingInterceptor(logger).apply {
        level = HttpLoggingInterceptor.Level.HEADERS
        listOf(
            "Authorization", "Proxy-Authorization", "x-api-key", "x-goog-api-key", "api-key",
            "Cookie", "Set-Cookie", "x-auth-token", "x-access-token",
        ).forEach(::redactHeader)
        redactQueryParams("key", "api_key", "access_token", "token")
    }
    return Interceptor { chain ->
        if (chain.request().tag(FilledSecrets::class.java) != null) chain.proceed(chain.request())
        else headers.intercept(chain)
    }
}
