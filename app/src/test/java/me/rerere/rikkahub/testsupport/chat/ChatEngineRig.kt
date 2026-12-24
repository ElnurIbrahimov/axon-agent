package me.rerere.rikkahub.testsupport.chat

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.LocalToolSource
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.service.ChatForegroundGate
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.testsupport.TestWorkManager
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * The real [ChatService] on the JVM (docs/references/chat-engine-test-rig.md): the app's own Koin
 * modules over an in-memory database, with four things swapped - the model ([GatedScriptedProvider],
 * registered as "openai"), the built-in tools ([tools]), the settings store (in memory) and the
 * foreground service (a no-op). Everything else is the production code.
 *
 * Robolectric runs the test on the main looper, and ChatService posts to Dispatchers.Main, so the
 * rig never blocks that thread: [drive] and [awaitState] idle the looper while they wait.
 * One rig per test; [close] stops Koin and the database.
 *
 * What runs on the test thread, in one order: everything posted to Main, every database task
 * (Room's query and transaction executor is the main looper) and the turn itself (the loop's
 * dispatcher seam is Main here, so a reply streams and is collected without a second thread).
 * What still runs on real threads, because the engine names Dispatchers.Default and IO directly
 * at over 30 call sites on this path (the session scope, tool bodies, parallel tools, the
 * persistence writer, memory and side jobs) and DataStore keeps its own: their work interleaves
 * with the test thread as it does on the phone. [waitUntil] wakes on their next post to Main.
 *
 * A restart: [endProcess] stops one rig's coroutines and keeps its database open, and a second rig
 * built over that [database] is the app started again with the chat as it was saved.
 */
internal class ChatEngineRig(
    tools: List<Tool> = emptyList(),
    /** The foreground service the engine holds while it works; a no-op unless a test watches it. */
    foregroundGate: ChatForegroundGate? = null,
    /** The database an earlier rig's [endProcess] left open; null: a new, empty one. */
    database: AppDatabase? = null,
    /**
     * Where the turn runs. Main (the default) keeps it on the test thread with no buffer between
     * the loop and the engine; Dispatchers.IO is the phone's arrangement, for the test of what that
     * buffer changes.
     */
    loopDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main,
    /** Keeps every SQL statement the database runs in [queries], for a test that checks what was read. */
    recordQueries: Boolean = false,
    /**
     * When set, requests go through the app's own OpenAI client and are answered here, as a host
     * would: for what [provider], which never touches HTTP, cannot show. [provider] is then unused.
     */
    host: okhttp3.Interceptor? = null,
    configure: (Settings) -> Settings = { it },
) : AutoCloseable {

    val app: Application = RuntimeEnvironment.getApplication()

    /** The statements run so far, when the rig was made with recordQueries. */
    val queries = CopyOnWriteArrayList<String>()

    /** Wall time already moved onto the looper's clock (see [waitUntil]); first, as init waits. */
    private var clockSyncedAtNs = System.nanoTime()

    /** Failures that escaped to the app scope. A test asserts it stays empty. */
    val uncaught = CopyOnWriteArrayList<Throwable>()
    val scope = AppScope(onUncaught = { uncaught += it })

    // Room's work runs on the main looper, as tasks the rig runs in turn with everything else
    // posted there: one database thread (the test's), in the order the work was asked for. Room's
    // shared default executor served every test in the JVM (one an earlier test left busy stalled
    // a scenario's writes on CI), and the rig's own pool of four let reads and writes race. Room
    // runs a transaction inside runBlocking on this executor, so a transaction body must not wait
    // for Main; the app's are DAO calls only.
    private val mainHandler = android.os.Handler(Looper.getMainLooper())
    private val dbOnMain = java.util.concurrent.Executor { task -> mainHandler.post(task) }

    val db: AppDatabase = database ?: Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
        .allowMainThreadQueries()
        .setQueryExecutor(dbOnMain)
        .setTransactionExecutor(dbOnMain)
        .addCallback(object : RoomDatabase.Callback() {
            // The real message_fts is an FTS5 table with the native "simple" tokenizer, which
            // the JVM cannot load. A plain table with the same columns takes the writes.
            override fun onOpen(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS message_fts (text TEXT, node_id TEXT, message_id TEXT, " +
                        "conversation_id TEXT, title TEXT, update_at TEXT)",
                )
            }
        })
        .apply { if (recordQueries) setQueryCallback({ sql, _ -> queries += sql }, { task -> task.run() }) }
        .build()

    val provider = GatedScriptedProvider()
    val model = Model(modelId = MODEL_ID, displayName = "Rig model", abilities = listOf(ModelAbility.TOOL))
    private val providerSetting = ProviderSetting.OpenAI(name = "Rig", models = listOf(model))

    @Volatile private var prefs: Preferences = emptyPreferences()
    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(prefs) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(prefs).also { prefs = it }
    }

    @Volatile private var queuedPrefs: Preferences = emptyPreferences()
    private val queuedPrefsLock = kotlinx.coroutines.sync.Mutex()

    /** Queued-input writes begun and finished so far. */
    val queuedWritesStarted = java.util.concurrent.atomic.AtomicInteger()
    val queuedWritesDone = java.util.concurrent.atomic.AtomicInteger()

    /** Replaces the kept queued input with [raw], as a damaged file would hold it. */
    fun corruptQueuedInput(raw: String) {
        queuedPrefs = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.stringPreferencesKey("queued_input_state_json") to raw,
        )
    }

    /** The queued-input write with this number (1-based) waits for [queuedWriteGate]; 0 holds none. */
    @Volatile var holdQueuedWrite: Int = 0
    val queuedWriteGate = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Runs right after a queued-input write committed, in the writer's coroutine (null = nothing). */
    @Volatile var afterQueuedWrite: (suspend () -> Unit)? = null

    /** The kept queued input, in memory (it outlives [ChatService.dropSession], as on disk). */
    val queuedInput = me.rerere.rikkahub.service.QueuedInputStore(
        app,
        object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { emit(queuedPrefs) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                if (queuedWritesStarted.incrementAndGet() == holdQueuedWrite) queuedWriteGate.await()
                return try {
                    queuedPrefsLock.withLock { transform(queuedPrefs).also { queuedPrefs = it } }
                        .also { afterQueuedWrite?.invoke() }
                } finally {
                    queuedWritesDone.incrementAndGet()
                }
            }
        },
    )

    /** Every context the engine built the local tools with, in order. */
    val toolContexts = CopyOnWriteArrayList<ToolInvocationContext>()

    /**
     * When set, the built-in tools come from here instead of [tools] (the app's real LocalTools,
     * say), with the assistant's own switches and the engine's own invocation context.
     */
    @Volatile var toolSourceOverride: LocalToolSource? = null

    private val toolSource = object : LocalToolSource {
        override fun getTools(options: List<LocalToolOption>, invocationContext: ToolInvocationContext): List<Tool> {
            toolContexts += invocationContext
            return toolSourceOverride?.getTools(options, invocationContext) ?: tools
        }
    }

    private val noForeground = foregroundGate ?: object : ChatForegroundGate {
        override fun start(context: Context) = Unit
        override fun stop(context: Context) = Unit
        override suspend fun awaitReady() = true
    }

    val koin: Koin

    /** The rig's own HTTP client, shut in [close] so its threads and pool don't outlive the test. */
    private val http = OkHttpClient.Builder().apply { host?.let { addInterceptor(it) } }.build()

    init {
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(app)
        // Robolectric leaves it null; the workspace manager builds a File from it.
        if (app.applicationInfo.nativeLibraryDir == null) app.applicationInfo.nativeLibraryDir = app.filesDir.path
        val overrides = module {
            single { scope }
            single { db }
            single { SettingsStore(app, scope, dataStore) }
            single { ProviderManager(http, app).apply { if (host == null) registerProvider("openai", provider) } }
            single<LocalToolSource> { toolSource }
            // The loop's dispatcher seam (production: Dispatchers.IO). On Main the turn's stream is
            // produced and collected on the test thread, so its chunks, pauses and failures reach
            // the engine in one order instead of across a flowOn buffer.
            single {
                me.rerere.rikkahub.data.ai.GenerationLoop(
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
                    dispatcher = loopDispatcher,
                )
            }
            single {
                ChatService(
                    context = app,
                    appScope = get(),
                    appEventBus = get(),
                    settingsStore = get(),
                    conversationRepo = get(),
                    memoryRepository = get(),
                    generationLoop = get(),
                    translationHandler = get(),
                    templateTransformer = get(),
                    providerManager = get(),
                    localTools = toolSource,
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
                    foregroundGate = noForeground,
                    queuedInputStore = queuedInput,
                )
            }
        }
        koin = startKoin {
            androidContext(app)
            allowOverride(true)
            modules(appModule, dataSourceModule, repositoryModule, overrides)
        }.koin
        drive {
            settings.update { current ->
                configure(
                    current.copy(
                        providers = listOf(providerSetting),
                        chatModelId = model.id,
                    ),
                )
            }
        }
        awaitSettings { it.providers.any { p -> p.id == providerSetting.id } }
    }

    val settings: SettingsStore get() = koin.get()
    val service: ChatService by lazy { koin.get() }
    val repo: ConversationRepository get() = koin.get()

    /** Runs [block] on the app scope (the main looper) and idles the looper until it is done. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> drive(timeoutMs: Long = 5_000, block: suspend CoroutineScope.() -> T): T {
        val result: Deferred<T> = scope.async { block() }
        waitUntil(timeoutMs, "drive") { result.isCompleted }
        result.getCompletionExceptionOrNull()?.let { throw it }
        return result.getCompleted()
    }

    /** Idles the looper until [predicate] holds for the live conversation. */
    fun awaitState(id: Uuid, timeoutMs: Long = 5_000, predicate: (Conversation) -> Boolean): Conversation {
        var last: Conversation? = null
        waitUntil(timeoutMs, { "conversation $id never matched; last: ${last?.currentMessages?.map { it.role to it.toText() }}" }) {
            last = service.getConversationFlow(id).value
            predicate(last!!)
        }
        return last!!
    }

    /** Waits until no generation runs for [id]. */
    fun awaitIdle(id: Uuid, timeoutMs: Long = 5_000): Conversation {
        waitUntil(timeoutMs, "generation for $id never ended") { id !in service.generatingConversationIds() }
        return service.getConversationFlow(id).value
    }

    /**
     * Gives the engine a companion store in memory and returns it. The app's own store is one file
     * for the whole test process that takes no second write, so a test that reads or writes the
     * continuity record calls this before the engine is first used.
     */
    fun companionInMemory(): me.rerere.rikkahub.data.companion.CompanionPreferences {
        val held = java.util.concurrent.atomic.AtomicReference(emptyPreferences())
        val lock = kotlinx.coroutines.sync.Mutex()
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { emit(held.get()) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                lock.withLock { transform(held.get()).also { held.set(it) } }
        }
        val companion = me.rerere.rikkahub.data.companion.CompanionPreferences(app, store)
        koin.loadModules(listOf(module { single { companion } }), allowOverride = true)
        return companion
    }

    /** Waits until [read] gives a value, and returns it. */
    fun <T : Any> awaitValue(
        timeoutMs: Long = 10_000,
        what: () -> String = { "the value never came" },
        read: () -> T?,
    ): T {
        var value: T? = null
        waitUntil(timeoutMs, what) { read()?.also { value = it } != null }
        return value!!
    }

    /** Waits until [id]'s memory work (extraction, distillation) has finished. */
    fun awaitMemoryWork(id: Uuid, timeoutMs: Long = 20_000) {
        waitUntil(timeoutMs, "memory work for $id never ended") { !service.hasMemoryWork(id) }
    }

    /** Waits until the paused reply reached its gate. */
    fun awaitGate(gate: GatedScriptedProvider.Gate, timeoutMs: Long = 5_000) {
        waitUntil(timeoutMs, "the scripted reply never reached its pause") { gate.reached.isCompleted }
    }

    /** A new chat holding [history]. */
    fun newChat(history: List<UIMessage> = emptyList()): Uuid {
        val id = Uuid.random()
        drive {
            service.initializeConversation(id)
            if (history.isNotEmpty()) {
                service.saveConversation(id, service.getConversationFlow(id).value.copy(messageNodes = history.map { MessageNode.of(it) }))
            }
        }
        return id
    }

    fun send(id: Uuid, text: String) {
        drive { service.sendMessage(id, listOf(UIMessagePart.Text(text))) }
    }

    /** The conversation as the database holds it. */
    fun persisted(id: Uuid): Conversation? = drive { repo.getConversationById(id) }

    private fun awaitSettings(predicate: (Settings) -> Boolean) {
        waitUntil(5_000, "settings never applied") { predicate(settings.settingsFlow.value) }
    }

    private fun waitUntil(timeoutMs: Long, what: String, done: () -> Boolean) =
        waitUntil(timeoutMs, { what }, done)

    /**
     * Runs the main looper until [done] holds: the engine's Main work, the database and the turn
     * all run here, on the test thread. The looper's clock follows the wall clock, so delayed
     * Main work (the stream coalescer's trailing flush, a timeout) runs when it would on the
     * phone, in step with the real threads' delays. With nothing due, the thread waits on the
     * looper's queue and wakes at the next post or the next scheduled task. The wait is capped
     * at [POLL_MS] only because work on the engine's real threads (see the class comment) can
     * change what [done] reads without posting anything to Main.
     */
    private fun waitUntil(timeoutMs: Long, what: () -> String, done: () -> Boolean) {
        // The paused looper (Robolectric's default mode) is the one that can wait for a post.
        val looper = shadowOf(Looper.getMainLooper()) as org.robolectric.shadows.ShadowPausedLooper
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val elapsedMs = (System.nanoTime() - clockSyncedAtNs) / 1_000_000
            clockSyncedAtNs += elapsedMs * 1_000_000
            // Runs every task due by then in time order, the ones they post included.
            looper.idleFor(java.time.Duration.ofMillis(elapsedMs))
            if (done()) return
            check(System.nanoTime() < deadline) { what() }
            val next = looper.nextScheduledTaskTime.toMillis()
            val untilNext = if (next == 0L) POLL_MS else (next - android.os.SystemClock.uptimeMillis()).coerceIn(1, POLL_MS)
            looper.poll(untilNext)
        }
    }

    override fun close() = close(keepDatabase = false)

    /**
     * The app's process ends, as when the phone kills it: every coroutine of this rig stops, and the
     * database stays open, holding what was saved, for a rig built over it next.
     */
    fun endProcess(): AppDatabase {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        close(keepDatabase = true)
        return db
    }

    /** Closed already ([endProcess] or [close]): a second close does nothing. */
    private var closed = false

    private fun close(keepDatabase: Boolean) {
        if (closed) return
        closed = true
        runCatching { service.cleanup() }
        // The room side sets this process-wide on its first use; it must not outlive this rig's engine.
        me.rerere.rikkahub.subagent.SubAgentSpend.sink = null
        stopKoin()
        if (!keepDatabase) db.close()
        runCatching {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    companion object {
        const val MODEL_ID = "rig-model"

        /** The longest [waitUntil] waits for a post before it reads its condition again. */
        private const val POLL_MS = 5L
    }
}
