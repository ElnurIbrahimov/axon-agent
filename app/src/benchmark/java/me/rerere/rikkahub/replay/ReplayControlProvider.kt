package me.rerere.rikkahub.replay

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/**
 * The streaming frame benchmark's control surface. Benchmark build type only (src/benchmark).
 *
 *     adb shell content call --uri content://excp.rikkahub.benchmark.replay --method seed --arg table
 *     adb shell content call --uri content://excp.rikkahub.benchmark.replay --method reset
 *
 * `seed` starts [ReplayServer], adds a "Replay" provider whose base URL is that server, and
 * selects the scenario's model on the current assistant (scenarios: [ReplayServer.SCENARIOS]).
 * The first seed remembers the assistant's previous model; `reset` restores it, removes the
 * provider and stops the server. Seeding changes the selected model: run the benchmark on an
 * emulator, or reset after.
 */
class ReplayControlProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val caller = Binder.getCallingUid()
        if (caller != SHELL_UID && caller != ROOT_UID && caller != Process.myUid()) {
            throw SecurityException("replay control is for adb only")
        }
        val context = requireNotNull(context) { "provider not attached" }
        val store = awaitKoin().get<SettingsStore>()
        runBlocking {
            when (method) {
                "seed" -> {
                    val scenario = arg ?: ReplayServer.SCENARIOS.first()
                    require(scenario in ReplayServer.SCENARIOS) { "unknown scenario $scenario" }
                    ReplayServer.start(context.assets)
                    seed(context, store, scenario)
                }
                "reset" -> {
                    reset(context, store)
                    ReplayServer.stop()
                }
                else -> throw IllegalArgumentException("unknown method $method (seed | reset)")
            }
        }
        return Bundle().apply { putString("result", "ok") }
    }

    /** The provider is published before Application.onCreate starts Koin: wait for it. */
    private fun awaitKoin(): Koin {
        repeat(KOIN_WAIT_STEPS) {
            GlobalContext.getOrNull()?.let { return it }
            Thread.sleep(KOIN_WAIT_STEP_MS)
        }
        error("Koin did not start")
    }

    private suspend fun seed(context: Context, store: SettingsStore, scenario: String) {
        val modelId = modelIdOf(scenario)
        store.update { settings ->
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_ASSISTANT)) {
                val previous = settings.assistants.firstOrNull { it.id == settings.assistantId }?.chatModelId
                prefs.edit()
                    .putString(KEY_ASSISTANT, settings.assistantId.toString())
                    .putString(KEY_MODEL, previous?.toString())
                    .commit()
            }
            settings.copy(
                providers = settings.providers.filterNot { it.id == PROVIDER_ID } + replayProvider(),
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == settings.assistantId) assistant.copy(chatModelId = modelId) else assistant
                },
            )
        }
    }

    private suspend fun reset(context: Context, store: SettingsStore) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val assistantId = prefs.getString(KEY_ASSISTANT, null)
        val previousModel = prefs.getString(KEY_MODEL, null)?.let { Uuid.parse(it) }
        store.update { settings ->
            settings.copy(
                providers = settings.providers.filterNot { it.id == PROVIDER_ID },
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id.toString() == assistantId) assistant.copy(chatModelId = previousModel) else assistant
                },
            )
        }
        prefs.edit().clear().commit()
    }

    private fun replayProvider() = ProviderSetting.OpenAI(
        id = PROVIDER_ID,
        name = "Replay",
        apiKey = "replay",
        baseUrl = "http://127.0.0.1:${ReplayServer.PORT}/v1",
        models = ReplayServer.SCENARIOS.map { scenario ->
            Model(modelId = "replay-$scenario", displayName = "Replay: $scenario", id = modelIdOf(scenario))
        },
    )

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
        const val KOIN_WAIT_STEPS = 100
        const val KOIN_WAIT_STEP_MS = 100L
        const val PREFS = "replay_benchmark"
        const val KEY_ASSISTANT = "assistant"
        const val KEY_MODEL = "model"

        /** Fixed ids, so a re-seed replaces the provider instead of adding a second one. */
        val PROVIDER_ID: Uuid = Uuid.parse("6f1c2a3e-0b7d-4e59-9a61-5e0d7c4b2a10")

        fun modelIdOf(scenario: String): Uuid =
            Uuid.parse("6f1c2a3e-0b7d-4e59-9a61-" + (ReplayServer.SCENARIOS.indexOf(scenario) + 1).toString().padStart(12, '0'))
    }
}
