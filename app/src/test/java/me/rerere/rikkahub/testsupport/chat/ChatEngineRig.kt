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
 */
internal class ChatEngineRig(
    tools: List<Tool> = emptyList(),
    /** The foreground service the engine holds while it works; a no-op unless a test watches it. */
    foregroundGate: ChatForegroundGate? = null,
    configure: (Settings) -> Settings = { it },
) : AutoCloseable {

    val app: Application = RuntimeEnvironment.getApplication()

    /** Failures that escaped to the app scope. A test asserts it stays empty. */
    val uncaught = CopyOnWriteArrayList<Throwable>()
    val scope = AppScope(onUncaught = { uncaught += it })

    // The rig's own database threads: Room's shared default executor serves every test in the
    // JVM, and one an earlier test left busy stalled a scenario's writes on CI.
    private val dbThreads = java.util.concurrent.Executors.newFixedThreadPool(4)

    val db: AppDatabase = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
        .allowMainThreadQueries()
        .setQueryExecutor(dbThreads)
        .setTransactionExecutor(dbThreads)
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
    private val http = OkHttpClient()

    init {
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(app)
        // Robolectric leaves it null; the workspace manager builds a File from it.
        if (app.applicationInfo.nativeLibraryDir == null) app.applicationInfo.nativeLibraryDir = app.filesDir.path
        val overrides = module {
            single { scope }
            single { db }
            single { SettingsStore(app, scope, dataStore) }
            single { ProviderManager(http, app).apply { registerProvider("openai", provider) } }
            single<LocalToolSource> { toolSource }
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

    private fun waitUntil(timeoutMs: Long, what: () -> String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            // idleFor also moves the looper's clock, so delayed work on Main (the stream
            // coalescer's trailing flush) runs as it would in real time.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
            if (done()) return
            check(System.currentTimeMillis() < deadline) { what() }
            // Background work (database, tool bodies on IO) needs wall time to post back.
            Thread.sleep(5)
        }
    }

    override fun close() {
        runCatching { service.cleanup() }
        stopKoin()
        db.close()
        dbThreads.shutdownNow()
        runCatching {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    companion object {
        const val MODEL_ID = "rig-model"
    }
}
