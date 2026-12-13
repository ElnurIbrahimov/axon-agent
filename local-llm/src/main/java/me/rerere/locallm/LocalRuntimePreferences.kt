package me.rerere.locallm

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.math.roundToLong

private val Context.localRuntimeDataStore by preferencesDataStore(name = "local_runtime_prefs")

/**
 * Persistent state for the on-device runtimes:
 *  - what decides CPU versus GPU: the user's own switch, and a native GPU crash the launch sweep
 *    inferred (see [CpuDecision]); plus what the last load actually ran on and why the GPU did
 *    not start, both for display only;
 *  - the installed-models index per runtime (filename -> absolute path on disk);
 *  - per-model flags (vision unavailable, "load anyway", llama.cpp context ceilings, speeds);
 *  - llama.cpp's own switches (threads on the fast cores, prompt checkpoints, saved prompt starts).
 *
 * One DataStore instance, keyed on the [LocalRuntime]'s displayName so a future third runtime
 * doesn't need a schema migration. [store] is the app's own file; a test hands in another.
 */
class LocalRuntimePreferences(
    context: Context,
    private val store: DataStore<Preferences> = context.localRuntimeDataStore,
) {

    private val json = Json { ignoreUnknownKeys = true }

    private fun installedModelsKey(runtime: LocalRuntime) = Keys.installed(runtime)

    /** The default when the user has not chosen and no GPU crash was inferred. Computed once
     *  from the SoC: GPU for capable devices, CPU for Google Tensor (where LiteRT-LM 0.11.0's
     *  GPU path has a native SIGSEGV). [AcceleratorProbe.defaultForceCpu] carries the rationale.
     *  The launch sweep's crash markers and the runtime's GPU->CPU fallback both still backstop
     *  a wrong guess. */
    private val defaultForceCpu: Boolean by lazy {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            AcceleratorProbe.defaultForceCpu(
                socManufacturer = android.os.Build.SOC_MANUFACTURER,
                socModel = android.os.Build.SOC_MODEL,
            )
        } else {
            // SOC_* is API 31+. No Google Tensor device runs an OS this old, so we
            // cannot be on the crash class - default to the GPU fast path.
            false
        }
    }

    /** Per-runtime set of model filenames whose GPU vision encoder failed to initialise on
     *  this device. The provider seeds this from [LiteRtRuntime.LoadOutcome.visionFellBackToTextOnly]
     *  the first time a model loads. Stored as a JSON-encoded set so a future fourth field
     *  doesn't need a schema migration. The user can clear an entry via the settings row
     *  ("re-try vision") if they install a driver update or move the file to a capable device. */
    private fun visionUnavailableKey(runtime: LocalRuntime) = Keys.visionUnavailable(runtime)

    /** Model filenames the user explicitly chose to load despite
     *  the memory guard's refusal ("load anyway"). The hard gate still runs on every load;
     *  this set is the only bypass and it is per-file, so a different oversized model
     *  re-prompts. Stored as a JSON-encoded set like the vision flags. */
    private fun oversizedAllowedKey(runtime: LocalRuntime) = Keys.oversizedAllowed(runtime)

    /** Compiled-in SDK identifier. Bumped in lockstep with the dependency line in
     *  `local-llm/build.gradle.kts`. A mismatch with the persisted version triggers the
     *  one-shot invalidation in [runStartupResets]. */
    @Suppress("MemberVisibilityCanBePrivate")
    val currentSdkVersion: String = LITERTLM_SDK_VERSION

    /** Per-modelId last-known telemetry sample: prefill tok/s and decode tok/s. Stored as
     *  a JSON map: { modelId -> "prefillTps|decodeTps|specDecodingEngaged|sampledAtMs" }. */
    private fun perfTelemetryKey(runtime: LocalRuntime) = Keys.perfTelemetry(runtime)

    data class PerfSample(
        val modelId: String,
        val prefillTps: Double,
        val decodeTps: Double,
        val specDecodingEngaged: Boolean,
        val sampledAtMs: Long,
    )

    private fun encodePerfMap(map: Map<String, PerfSample>): String =
        json.encodeToString(
            MapSerializer(String.serializer(), String.serializer()),
            map.mapValues { (_, s) ->
                "${s.prefillTps}|${s.decodeTps}|${s.specDecodingEngaged}|${s.sampledAtMs}"
            },
        )

    private fun decodePerfMap(raw: String?): Map<String, PerfSample> {
        if (raw.isNullOrBlank()) return emptyMap()
        val rawMap = runCatching {
            json.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()),
                raw,
            )
        }.getOrDefault(emptyMap())
        return rawMap.mapNotNull { (modelId, packed) ->
            val parts = packed.split("|")
            if (parts.size < 4) return@mapNotNull null
            val prefill = parts[0].toDoubleOrNull() ?: return@mapNotNull null
            val decode = parts[1].toDoubleOrNull() ?: return@mapNotNull null
            val spec = parts[2].toBooleanStrictOrNull() ?: false
            val ts = parts[3].toLongOrNull() ?: return@mapNotNull null
            modelId to PerfSample(modelId, prefill, decode, spec, ts)
        }.toMap()
    }

    /** Observe the last-known perf sample for every model under [runtime]. */
    fun perfTelemetryFlow(runtime: LocalRuntime): Flow<Map<String, PerfSample>> =
        store.data.map { decodePerfMap(it[perfTelemetryKey(runtime)]) }

    /** One-shot read of the perf sample for [modelId], if any. */
    suspend fun perfTelemetry(runtime: LocalRuntime, modelId: String): PerfSample? =
        perfTelemetryFlow(runtime).first()[modelId]

    /** Record the latest perf sample for [modelId]. Overwrites the prior sample for the
     *  same modelId; other models' samples are preserved. */
    suspend fun setPerfTelemetry(runtime: LocalRuntime, sample: PerfSample) {
        store.edit { prefs ->
            val current = decodePerfMap(prefs[perfTelemetryKey(runtime)]).toMutableMap()
            current[sample.modelId] = sample
            prefs[perfTelemetryKey(runtime)] = encodePerfMap(current)
        }
    }

    /**
     * How fast one model reads a prompt and writes a reply on one processor, learnt from its real
     * turns (see [recordSpeed]): an exponentially weighted average, so it follows a phone that
     * warms up or a model that changed. [decodeTokensPerSecond] is 0 until a turn wrote enough to
     * measure it. [fixedCostMs] is a turn's work outside reading and writing (templating, setup).
     */
    /** A [speedKey] read back: the model, the processor and the threads. */
    data class SpeedKeyParts(val modelId: String, val accelerator: String, val threads: Int)

    data class SpeedSample(
        val prefillTokensPerSecond: Double,
        val decodeTokensPerSecond: Double,
        val fixedCostMs: Long,
        /** What the average was learnt from: each turn's new tokens in 512-token units (see
         *  [foldSpeed]); one per turn for samples stored before turns were weighed. */
        val samples: Int,
    )

    /**
     * The speed sample for [modelId] on [accelerator] with [threads] (llama.cpp's thread count;
     * LiteRT picks its own threads and keeps its samples under 0), or null before a turn taught
     * one.
     */
    suspend fun speedSample(runtime: LocalRuntime, modelId: String, accelerator: String, threads: Int): SpeedSample? =
        readSpeedSample(store.data.first(), runtime, speedKey(modelId, accelerator, threads))

    /** Every speed learnt for [runtime], by [speedKey]: the model, the processor and the threads. */
    fun speedSamplesFlow(runtime: LocalRuntime): Flow<Map<String, SpeedSample>> =
        store.data.map { decodeSpeedSamples(it[Keys.speedSamples(runtime)]) }

    /**
     * Folds one finished turn into the sample for its model and processor (see [speedSample]):
     * [newTokens] prompt tokens read (the reused ones do not count) in [promptMs], [decodedTokens]
     * written in [decodeMs], and [fixedCostMs]. A turn that read fewer than
     * [MIN_SPEED_SAMPLE_TOKENS] new tokens is skipped: fixed costs swamp its prompt speed.
     * Returns the updated sample, or null when the turn was skipped.
     */
    suspend fun recordSpeed(
        runtime: LocalRuntime,
        modelId: String,
        accelerator: String,
        threads: Int,
        newTokens: Int,
        promptMs: Long,
        decodedTokens: Int,
        decodeMs: Long,
        fixedCostMs: Long,
    ): SpeedSample? {
        if (newTokens < MIN_SPEED_SAMPLE_TOKENS || promptMs <= 0) return null
        var updated: SpeedSample? = null
        store.edit { prefs ->
            updated = recordSpeedIn(
                prefs, runtime, speedKey(modelId, accelerator, threads),
                newTokens, promptMs, decodedTokens, decodeMs, fixedCostMs,
            )
        }
        return updated
    }

    /**
     * Forgets [runtime]'s learnt speeds when they were learnt on another build of its engine than
     * [engineBuild], and records [engineBuild]; true when speeds were dropped. For llama.cpp, whose
     * build the launch reset cannot see: that one follows the LiteRT runtime's version.
     */
    suspend fun resetSpeedsIfEngineChanged(runtime: LocalRuntime, engineBuild: String): Boolean {
        var dropped = false
        store.edit { prefs -> dropped = applyEngineBuild(prefs, runtime, engineBuild) }
        return dropped
    }

    /** What [runStartupResets] did, for the launch log and the crash-marker clean-up. */
    data class StartupResets(
        /** The runtime version differs from the one the stored decisions were made under. */
        val sdkChanged: Boolean,
        /** The one-time GPU retry ran on this launch. */
        val gpuRetryRan: Boolean,
        /** That retry found and removed the CPU pin the old crash sweep left. */
        val legacyCpuPinCleared: Boolean,
    )

    /**
     * The runtime-version reset and the one-time GPU retry, in one edit (see [applyStartupResets]).
     * Idempotent: a second call in the same process changes nothing. Safe to call from app start.
     */
    suspend fun runStartupResets(runtime: LocalRuntime): StartupResets {
        var result = StartupResets(sdkChanged = false, gpuRetryRan = false, legacyCpuPinCleared = false)
        store.edit { prefs ->
            result = applyStartupResets(prefs, runtime, currentSdkVersion)
        }
        return result
    }

    companion object {
        /** The LiteRT-LM version this build compiled against, generated from the version
         *  catalog entry the module actually depends on. Reading it from BuildConfig means
         *  the dependency and this value cannot drift: bumping the catalog alone is enough
         *  to invalidate the persisted SDK-coupled decisions on the next launch. */
        val LITERTLM_SDK_VERSION: String = BuildConfig.LITERTLM_SDK_VERSION

        /**
         * The launch-time reset, as a pure edit of the stored preferences.
         *
         * 1. Runtime-version reset: when the compiled-in version differs from the stored one
         *    (first launch included), the decisions made under the old version go: the last-used
         *    accelerator, the vision-unavailable flags, the crash banner, the inferred GPU crash
         *    and the last GPU start failure. So do the learnt speeds, measured on the old
         *    engine. The user's own switch stays.
         * 2. One-time GPU retry (`gpu_retry_v1`): the old crash sweep wrote its CPU pin into the
         *    user's own switch, re-forced it on every launch and made it look like a choice; a
         *    dismissed banner left the pin behind with no trace, and the old switch's text
         *    ("Off by default") misdescribed it. So a stored CPU pin cannot be told from a choice
         *    and is removed once; the user's switch decides from then on. The banner (it
         *    promises an automatic CPU switch that no longer exists) and the last-used
         *    accelerator go too. The pin is read before step 1 runs, so an update that also
         *    changes the runtime version still finds it.
         */
        internal fun applyStartupResets(
            prefs: MutablePreferences,
            runtime: LocalRuntime,
            currentSdkVersion: String,
        ): StartupResets {
            val legacyPin = prefs[Keys.forceCpu(runtime)] == true
            val sdkChanged = prefs[Keys.sdkVersion(runtime)] != currentSdkVersion
            if (sdkChanged) {
                prefs.remove(Keys.accelerator(runtime))
                prefs.remove(Keys.visionUnavailable(runtime))
                prefs.remove(Keys.crashRecovery(runtime))
                prefs.remove(Keys.gpuCrash(runtime))
                prefs.remove(Keys.gpuInitFailure(runtime))
                prefs.remove(Keys.speedSamples(runtime))
                prefs[Keys.sdkVersion(runtime)] = currentSdkVersion
            }
            val retryRan = prefs[Keys.gpuRetryV1(runtime)] != true
            if (retryRan) {
                if (legacyPin) prefs.remove(Keys.forceCpu(runtime))
                prefs.remove(Keys.crashRecovery(runtime))
                prefs.remove(Keys.accelerator(runtime))
                prefs[Keys.gpuRetryV1(runtime)] = true
            }
            return StartupResets(
                sdkChanged = sdkChanged,
                gpuRetryRan = retryRan,
                legacyCpuPinCleared = retryRan && legacyPin,
            )
        }

        /** Turns that read fewer new prompt tokens than this teach nothing about the prompt
         *  speed: the fixed costs of a turn swamp it. */
        const val MIN_SPEED_SAMPLE_TOKENS = 256

        /** Turns that wrote fewer tokens than this teach nothing about the reply speed. */
        private const val MIN_DECODE_SAMPLE_TOKENS = 8

        /** Weight of the newest turn once a few were seen; the first ones are averaged. */
        private const val SPEED_WEIGHT = 0.3

        /**
         * A turn counts in the average by the new tokens it read, in units of this many (the
         * prompt llama.cpp's speed test reads): reading slows down as the prompt grows, so a long
         * chat prompt says more about the long prompts the prompt budget sizes than a short one.
         */
        private const val SPEED_UNIT_TOKENS = 512

        /** A turn counts at most this many units. */
        private const val MAX_TURN_UNITS = 16

        /** A turn of this many units or more keeps the whole [SPEED_WEIGHT]; a shorter one its
         *  share of it. */
        private const val FULL_WEIGHT_UNITS = 2

        /** The units a sample stops counting at, far past where [SPEED_WEIGHT] decides. */
        private const val MAX_SAMPLE_UNITS = 1_000_000

        /** Where the speed of [modelId] on [accelerator] with [threads] is kept ([speedSamplesFlow]). */
        fun speedKey(modelId: String, accelerator: String, threads: Int): String =
            "$modelId|$accelerator|$threads"

        /** [speedKey]'s parts, or null for a key it did not make. The model comes first and may
         *  itself hold the separator, so the processor and the threads are read from the end. */
        fun parseSpeedKey(key: String): SpeedKeyParts? {
            val threads = key.substringAfterLast('|', missingDelimiterValue = "").toIntOrNull() ?: return null
            val rest = key.substringBeforeLast('|')
            if ('|' !in rest) return null
            return SpeedKeyParts(rest.substringBeforeLast('|'), rest.substringAfterLast('|'), threads)
        }

        /**
         * Removes every flag kept for one model file of [runtime]: its place in the installed index,
         * the vision and "load anyway" marks, its context ceiling, its last telemetry sample and every
         * speed learnt for it, on any processor. A file installed again under that name starts over.
         */
        internal fun forgetModelIn(prefs: MutablePreferences, runtime: LocalRuntime, fileName: String) {
            editStoredMap(prefs, Keys.installed(runtime)) { it - fileName }
            editStoredSet(prefs, Keys.visionUnavailable(runtime)) { it - fileName }
            editStoredSet(prefs, Keys.oversizedAllowed(runtime)) { it - fileName }
            editStoredMap(prefs, Keys.contextCaps(runtime)) { it - fileName }
            editStoredMap(prefs, Keys.perfTelemetry(runtime)) { it - fileName }
            editStoredMap(prefs, Keys.speedSamples(runtime)) { all -> all.filterKeys { parseSpeedKey(it)?.modelId != fileName } }
        }

        /** Rewrites the JSON map stored under [key] with [change]; an empty result removes the key. An
         *  unreadable map is left as it is: nothing in it could be told apart. */
        private fun editStoredMap(
            prefs: MutablePreferences,
            key: Preferences.Key<String>,
            change: (Map<String, String>) -> Map<String, String>,
        ) {
            val raw = prefs[key] ?: return
            val serializer = MapSerializer(String.serializer(), String.serializer())
            val current = try {
                Json.decodeFromString(serializer, raw)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unreadable ${key.name}; left as it is", e)
                return
            }
            val next = change(current)
            if (next == current) return
            if (next.isEmpty()) prefs.remove(key) else prefs[key] = Json.encodeToString(serializer, next)
        }

        /** [editStoredMap] for a JSON set. */
        private fun editStoredSet(prefs: MutablePreferences, key: Preferences.Key<String>, change: (Set<String>) -> Set<String>) {
            val raw = prefs[key] ?: return
            val serializer = SetSerializer(String.serializer())
            val current = try {
                Json.decodeFromString(serializer, raw)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unreadable ${key.name}; left as it is", e)
                return
            }
            val next = change(current)
            if (next == current) return
            if (next.isEmpty()) prefs.remove(key) else prefs[key] = Json.encodeToString(serializer, next)
        }

        /**
         * [previous] with one more turn folded in, or null when the turn teaches nothing: fewer
         * than [MIN_SPEED_SAMPLE_TOKENS] new tokens, or no prompt time measured. Each turn counts by
         * the new tokens it read ([SPEED_UNIT_TOKENS]; [SpeedSample.samples] adds them up): the
         * first turns are an average weighed that way, so a long chat prompt outweighs the short
         * speed test at once, and later the newest keeps [SPEED_WEIGHT], or its share of it when
         * it read under [FULL_WEIGHT_UNITS] units. Turns of one length are a plain average for the
         * first three and weighted from the fourth. A turn that wrote too little to time leaves the
         * reply speed as it was.
         */
        internal fun foldSpeed(
            previous: SpeedSample?,
            newTokens: Int,
            promptMs: Long,
            decodedTokens: Int,
            decodeMs: Long,
            fixedCostMs: Long,
        ): SpeedSample? {
            if (newTokens < MIN_SPEED_SAMPLE_TOKENS || promptMs <= 0) return null
            val prefill = newTokens * 1000.0 / promptMs
            val decode = if (decodedTokens >= MIN_DECODE_SAMPLE_TOKENS && decodeMs > 0) {
                decodedTokens * 1000.0 / decodeMs
            } else {
                null
            }
            val fixed = fixedCostMs.coerceAtLeast(0L)
            val units = (newTokens / SPEED_UNIT_TOKENS).coerceIn(1, MAX_TURN_UNITS)
            if (previous == null) {
                return SpeedSample(prefill, decode ?: 0.0, fixed, samples = units)
            }
            val weight = maxOf(
                SPEED_WEIGHT * minOf(units, FULL_WEIGHT_UNITS) / FULL_WEIGHT_UNITS,
                units.toDouble() / (previous.samples.coerceAtLeast(0) + units),
            )
            fun blend(old: Double, new: Double): Double = old + (new - old) * weight
            return SpeedSample(
                prefillTokensPerSecond = blend(previous.prefillTokensPerSecond, prefill),
                decodeTokensPerSecond = when {
                    decode == null -> previous.decodeTokensPerSecond
                    previous.decodeTokensPerSecond <= 0.0 -> decode
                    else -> blend(previous.decodeTokensPerSecond, decode)
                },
                fixedCostMs = blend(previous.fixedCostMs.toDouble(), fixed.toDouble()).roundToLong(),
                samples = (previous.samples.coerceAtLeast(0) + units).coerceAtMost(MAX_SAMPLE_UNITS),
            )
        }

        /** [resetSpeedsIfEngineChanged] as an edit of the stored preferences. */
        internal fun applyEngineBuild(prefs: MutablePreferences, runtime: LocalRuntime, engineBuild: String): Boolean {
            if (prefs[Keys.engineBuild(runtime)] == engineBuild) return false
            prefs[Keys.engineBuild(runtime)] = engineBuild
            val hadSpeeds = prefs[Keys.speedSamples(runtime)] != null
            prefs.remove(Keys.speedSamples(runtime))
            return hadSpeeds
        }

        /** The sample stored under [key] (see [speedKey]) for [runtime], or null. */
        internal fun readSpeedSample(prefs: Preferences, runtime: LocalRuntime, key: String): SpeedSample? =
            decodeSpeedSamples(prefs[Keys.speedSamples(runtime)])[key]

        /** [foldSpeed] into the sample stored under [key], written back; null and nothing
         *  written when the turn teaches nothing. */
        internal fun recordSpeedIn(
            prefs: MutablePreferences,
            runtime: LocalRuntime,
            key: String,
            newTokens: Int,
            promptMs: Long,
            decodedTokens: Int,
            decodeMs: Long,
            fixedCostMs: Long,
        ): SpeedSample? {
            val all = decodeSpeedSamples(prefs[Keys.speedSamples(runtime)]).toMutableMap()
            val updated = foldSpeed(all[key], newTokens, promptMs, decodedTokens, decodeMs, fixedCostMs)
                ?: return null
            all[key] = updated
            prefs[Keys.speedSamples(runtime)] = Json.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                all.mapValues { (_, s) ->
                    "${s.prefillTokensPerSecond}|${s.decodeTokensPerSecond}|${s.fixedCostMs}|${s.samples}"
                },
            )
            return updated
        }

        private fun decodeSpeedSamples(raw: String?): Map<String, SpeedSample> {
            if (raw.isNullOrBlank()) return emptyMap()
            val packed = try {
                Json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), raw)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unreadable speed samples; learning them again", e)
                return emptyMap()
            }
            return packed.mapNotNull { (key, value) ->
                val parts = value.split('|')
                if (parts.size != 4) return@mapNotNull null
                val prefill = parts[0].toDoubleOrNull() ?: return@mapNotNull null
                val decode = parts[1].toDoubleOrNull() ?: return@mapNotNull null
                val fixed = parts[2].toLongOrNull() ?: return@mapNotNull null
                val samples = parts[3].toIntOrNull() ?: return@mapNotNull null
                key to SpeedSample(prefill, decode, fixed, samples)
            }.toMap()
        }
    }

    /** The stored key names. Persisted on users' devices: never rename one. */
    internal object Keys {
        /** What the last load ran on. Display only: never passed back in as a preference. */
        fun accelerator(runtime: LocalRuntime) = stringPreferencesKey("accel_${runtime.displayName}")

        /** The user's own switch. Only the settings switch writes it. */
        fun forceCpu(runtime: LocalRuntime) = booleanPreferencesKey("force_cpu_${runtime.displayName}")

        /** The crash banner: the accelerator a GPU crash was inferred on, until dismissed. */
        fun crashRecovery(runtime: LocalRuntime) = stringPreferencesKey("crash_recovery_${runtime.displayName}")

        fun visionUnavailable(runtime: LocalRuntime) = stringPreferencesKey("vision_unavailable_${runtime.displayName}")

        /** The runtime version the stored decisions were made under. */
        fun sdkVersion(runtime: LocalRuntime) = stringPreferencesKey("sdk_version_${runtime.displayName}")

        /** [InferredGpuCrash.encode]: a native GPU crash the launch sweep inferred. */
        fun gpuCrash(runtime: LocalRuntime) = stringPreferencesKey("gpu_crash_inferred_${runtime.displayName}")

        /** [GpuInitFailure.encode]: why the GPU did not start on the last load. */
        fun gpuInitFailure(runtime: LocalRuntime) = stringPreferencesKey("gpu_init_failure_${runtime.displayName}")

        /** Set once the one-time GPU retry in [applyStartupResets] has run. */
        fun gpuRetryV1(runtime: LocalRuntime) = booleanPreferencesKey("gpu_retry_v1_${runtime.displayName}")

        /** Per-model llama.cpp context ceilings, a JSON map of file name -> "max|failed|atMs". */
        fun contextCaps(runtime: LocalRuntime) = stringPreferencesKey("context_caps_${runtime.displayName}")

        /** Learnt speeds, a JSON map of "model|accelerator|threads" -> "prefill|decode|fixedMs|samples". */
        fun speedSamples(runtime: LocalRuntime) = stringPreferencesKey("speed_samples_${runtime.displayName}")

        /** The engine build the stored speeds were learnt on (llama.cpp's commit). */
        fun engineBuild(runtime: LocalRuntime) = stringPreferencesKey("engine_build_${runtime.displayName}")

        /** The installed-models index, a JSON map of file name -> absolute path. */
        fun installed(runtime: LocalRuntime) = stringPreferencesKey("installed_${runtime.displayName}")

        /** The files loaded despite the memory guard ("load anyway"), a JSON set. */
        fun oversizedAllowed(runtime: LocalRuntime) = stringPreferencesKey("oversized_allowed_${runtime.displayName}")

        /** The last telemetry sample per model, a JSON map of model -> "prefill|decode|spec|atMs". */
        fun perfTelemetry(runtime: LocalRuntime) = stringPreferencesKey("perf_telemetry_${runtime.displayName}")

        /** llama.cpp's threads stay on the fast cores. Absent: on. */
        fun pinThreads(runtime: LocalRuntime) = booleanPreferencesKey("pin_threads_${runtime.displayName}")

        /** llama.cpp saves prompt checkpoints, with a window cache cut to its window. Absent: on. */
        fun checkpoints(runtime: LocalRuntime) = booleanPreferencesKey("checkpoints_${runtime.displayName}")

        /** llama.cpp saves the start every chat of an assistant shares, and loads it. Absent: on. */
        fun savedStarts(runtime: LocalRuntime) = booleanPreferencesKey("saved_starts_${runtime.displayName}")

        /** The newest process exit the launch sweep has handled. */
        val exitSweepWatermark = longPreferencesKey("exit_sweep_watermark")
    }

    private fun decodeInstalledMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()),
                raw,
            )
        }.getOrDefault(emptyMap())
    }

    private fun decodeStringSet(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching {
            json.decodeFromString(SetSerializer(String.serializer()), raw)
        }.getOrDefault(emptySet())
    }

    /** What the last load ran on, for display. */
    fun acceleratorFlow(runtime: LocalRuntime): Flow<String?> =
        store.data.map { it[Keys.accelerator(runtime)] }

    /** Record what a load ran on. A load on the GPU also clears the last GPU start failure. */
    suspend fun setAccelerator(runtime: LocalRuntime, accel: String) {
        store.edit { prefs ->
            prefs[Keys.accelerator(runtime)] = accel
            if (accel == "GPU") prefs.remove(Keys.gpuInitFailure(runtime))
        }
    }

    private fun decisionFrom(prefs: Preferences, runtime: LocalRuntime): CpuDecision =
        CpuDecision.decide(
            userForceCpu = prefs[Keys.forceCpu(runtime)],
            crash = InferredGpuCrash.decode(prefs[Keys.gpuCrash(runtime)]),
            currentSdkVersion = currentSdkVersion,
            defaultForceCpu = defaultForceCpu,
        )

    /** The decision before the store was read: the device default. A settings switch starts
     *  here instead of at a hard-coded "CPU". */
    val initialCpuDecision: CpuDecision
        get() = CpuDecision(forceCpu = defaultForceCpu, source = CpuDecision.Source.DEVICE_DEFAULT)

    /** CPU or GPU, and why: the user's switch, a GPU crash inferred under this runtime
     *  version, or the device default (see [CpuDecision.decide]). */
    fun cpuDecisionFlow(runtime: LocalRuntime): Flow<CpuDecision> =
        store.data.map { decisionFrom(it, runtime) }

    suspend fun cpuDecision(runtime: LocalRuntime): CpuDecision = cpuDecisionFlow(runtime).first()

    /** The effective "run on the CPU", not just the user's switch (see [cpuDecisionFlow]). */
    suspend fun forceCpu(runtime: LocalRuntime): Boolean = cpuDecision(runtime).forceCpu

    /** The user's own switch. Nothing automatic writes it. */
    suspend fun setUserForceCpu(runtime: LocalRuntime, force: Boolean) {
        store.edit { it[Keys.forceCpu(runtime)] = force }
    }

    /** The status line of the settings tile and the Doctor, computed when read. */
    fun acceleratorStatusFlow(runtime: LocalRuntime): Flow<AcceleratorStatus> =
        store.data.map { prefs ->
            AcceleratorStatus(
                decision = decisionFrom(prefs, runtime),
                lastUsed = prefs[Keys.accelerator(runtime)],
                gpuInitFailure = GpuInitFailure.decode(prefs[Keys.gpuInitFailure(runtime)]),
            )
        }

    /** The launch sweep inferred a native GPU crash: record it, and raise the crash banner. */
    suspend fun recordGpuCrash(runtime: LocalRuntime, crash: InferredGpuCrash) {
        store.edit { prefs ->
            prefs[Keys.gpuCrash(runtime)] = crash.encode()
            prefs[Keys.crashRecovery(runtime)] = crash.accelerator
        }
    }

    /** "Try GPU again", or the user turning the GPU on: forget the inferred crash, its banner
     *  and the last GPU start failure. The user's switch is not touched. */
    suspend fun clearGpuFallback(runtime: LocalRuntime) {
        store.edit { prefs ->
            prefs.remove(Keys.gpuCrash(runtime))
            prefs.remove(Keys.crashRecovery(runtime))
            prefs.remove(Keys.gpuInitFailure(runtime))
        }
    }

    /** The GPU did not start on a load and the runtime fell back to the CPU in-process. */
    suspend fun setGpuInitFailure(runtime: LocalRuntime, failure: GpuInitFailure) {
        store.edit { it[Keys.gpuInitFailure(runtime)] = failure.encode() }
    }

    /** The newest process exit an earlier launch sweep handled (0 when none). */
    suspend fun exitSweepWatermark(): Long =
        store.data.first()[Keys.exitSweepWatermark] ?: 0L

    /** Move the handled-exit watermark forward; it never moves back. */
    suspend fun setExitSweepWatermark(timestampMs: Long) {
        store.edit { prefs ->
            if ((prefs[Keys.exitSweepWatermark] ?: 0L) < timestampMs) {
                prefs[Keys.exitSweepWatermark] = timestampMs
            }
        }
    }

    /** Per-runtime override for `EngineConfig.maxNumTokens`. Null (default) means use
     *  the per-model curated value from `LiteRtModelDefaults`. Setting it lets users
     *  unlock the headroom on capable models (e.g. Gemma 4 E2B's 32k context where
     *  Gallery's default is 4000). The model's underlying KV cache size is still a
     *  hard ceiling — Qwen's `ekv4096` files cannot exceed 4096 regardless of this. */
    fun maxNumTokensOverrideFlow(runtime: LocalRuntime): Flow<Int?> =
        store.data.map { it[maxNumTokensOverrideKey(runtime)] }

    suspend fun maxNumTokensOverride(runtime: LocalRuntime): Int? =
        maxNumTokensOverrideFlow(runtime).first()

    suspend fun setMaxNumTokensOverride(runtime: LocalRuntime, value: Int?) {
        store.edit { prefs ->
            if (value == null) prefs.remove(maxNumTokensOverrideKey(runtime))
            else prefs[maxNumTokensOverrideKey(runtime)] = value
        }
    }

    private fun maxNumTokensOverrideKey(runtime: LocalRuntime) =
        androidx.datastore.preferences.core.intPreferencesKey("max_tokens_${runtime.displayName}")

    /** Whether [runtime]'s threads stay on the fast cores (llama.cpp). On unless the owner turned it off. */
    fun pinThreadsFlow(runtime: LocalRuntime): Flow<Boolean> = store.data.map { it[Keys.pinThreads(runtime)] ?: true }

    suspend fun pinThreads(runtime: LocalRuntime): Boolean = pinThreadsFlow(runtime).first()

    suspend fun setPinThreads(runtime: LocalRuntime, pin: Boolean) {
        store.edit { it[Keys.pinThreads(runtime)] = pin }
    }

    /** Whether [runtime] checkpoints prompts (llama.cpp). On unless the owner turned it off. */
    fun checkpointsFlow(runtime: LocalRuntime): Flow<Boolean> = store.data.map { it[Keys.checkpoints(runtime)] ?: true }

    suspend fun checkpoints(runtime: LocalRuntime): Boolean = checkpointsFlow(runtime).first()

    suspend fun setCheckpoints(runtime: LocalRuntime, on: Boolean) {
        store.edit { it[Keys.checkpoints(runtime)] = on }
    }

    /** Whether [runtime] saves and loads the start chats share (llama.cpp's saved prompt starts). On
     *  unless the owner turned it off. */
    fun savedStartsFlow(runtime: LocalRuntime): Flow<Boolean> = store.data.map { it[Keys.savedStarts(runtime)] ?: true }

    suspend fun savedStarts(runtime: LocalRuntime): Boolean = savedStartsFlow(runtime).first()

    suspend fun setSavedStarts(runtime: LocalRuntime, on: Boolean) {
        store.edit { it[Keys.savedStarts(runtime)] = on }
    }

    /** Non-null while a GPU crash the launch sweep inferred has not been dismissed. Holds the
     *  accelerator that crashed so the banner can name it. Dismissing keeps the runtime on the
     *  CPU; "Try GPU again" clears both ([clearGpuFallback]). */
    fun crashRecoveryFlow(runtime: LocalRuntime): Flow<String?> =
        store.data.map { it[Keys.crashRecovery(runtime)] }

    suspend fun clearCrashRecovery(runtime: LocalRuntime) {
        store.edit { it.remove(Keys.crashRecovery(runtime)) }
    }

    /**
     * A context ceiling the launch sweep set for one llama.cpp model after Android stopped the
     * app for memory (or it crashed natively) while that model was loading at [failedContext]
     * tokens. The planner skips every size above [maxContext]. It lapses a week after the kill:
     * free memory changes, and one kill while the app sat in the background should not shrink
     * the model for good. [cause] is how the process ended; null for a cap stored before it was
     * kept.
     *
     * [refusesLoad]: the load that ended the app was already at the smallest size, so there was no
     * size to step down to and the next load would be stopped the same way. The model is not
     * loaded while this ceiling holds: the owner frees memory or picks a smaller model, and lifts it
     * ("Load anyway"); it also lapses with the rest of the ceiling. Only the launch sweep sets it,
     * for a kill it judged; a ceiling stored before it was kept never refuses.
     */
    data class ContextCap(
        val maxContext: Int,
        val failedContext: Int,
        val atMs: Long,
        val cause: Cause? = null,
        val refusesLoad: Boolean = false,
    ) {
        fun isLive(nowMs: Long): Boolean = nowMs - atMs < TTL_MS

        /** How the process that was loading the model ended. */
        enum class Cause(val id: String) {
            /** Android stopped it for memory (the low-memory killer, or a signal 9). */
            MEMORY("memory"),

            /** Native code crashed. */
            CRASH("crash"),
        }

        companion object {
            const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

            /** What marks a ceiling that refuses the load ([refusesLoad]), as its fifth part. */
            private const val REFUSES = "refuses"

            /** "max|failed|atMs", then "|cause" when the cause is known, then "|refuses" for a
             *  ceiling that refuses the load (after an empty cause when it is not known). */
            internal fun encode(cap: ContextCap): String {
                val base = "${cap.maxContext}|${cap.failedContext}|${cap.atMs}"
                return when {
                    cap.refusesLoad -> "$base|${cap.cause?.id.orEmpty()}|$REFUSES"
                    cap.cause != null -> "$base|${cap.cause.id}"
                    else -> base
                }
            }

            /** [encode] read back; a cap stored before the cause was kept has three parts, and one
             *  stored before the refusal was kept never refuses. */
            internal fun decode(packed: String): ContextCap? {
                val parts = packed.split('|')
                if (parts.size !in 3..5) return null
                val max = parts[0].toIntOrNull() ?: return null
                val failed = parts[1].toIntOrNull() ?: return null
                val at = parts[2].toLongOrNull() ?: return null
                val cause = parts.getOrNull(3)?.let { id -> Cause.entries.firstOrNull { it.id == id } }
                return ContextCap(max, failed, at, cause, refusesLoad = parts.getOrNull(4) == REFUSES)
            }
        }
    }

    /** The stored caps still live; a rewrite of the map drops the lapsed ones. */
    private fun decodeContextCaps(raw: String?): Map<String, ContextCap> =
        decodeAllContextCaps(raw).filterValues { it.isLive(System.currentTimeMillis()) }

    private fun decodeAllContextCaps(raw: String?): Map<String, ContextCap> {
        if (raw.isNullOrBlank()) return emptyMap()
        val rawMap = try {
            json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), raw)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "unreadable context caps; ignoring them", e)
            return emptyMap()
        }
        return rawMap.mapNotNull { (fileName, packed) ->
            ContextCap.decode(packed)?.let { fileName to it }
        }.toMap()
    }

    private fun encodeContextCaps(caps: Map<String, ContextCap>): String =
        json.encodeToString(
            MapSerializer(String.serializer(), String.serializer()),
            caps.mapValues { (_, c) -> ContextCap.encode(c) },
        )

    fun contextCapsFlow(runtime: LocalRuntime): Flow<Map<String, ContextCap>> =
        store.data.map { decodeContextCaps(it[Keys.contextCaps(runtime)]) }

    suspend fun contextCap(runtime: LocalRuntime, fileName: String): ContextCap? =
        contextCapsFlow(runtime).first()[fileName]

    suspend fun setContextCap(runtime: LocalRuntime, fileName: String, cap: ContextCap) {
        store.edit { prefs ->
            val current = decodeContextCaps(prefs[Keys.contextCaps(runtime)]).toMutableMap()
            current[fileName] = cap
            prefs[Keys.contextCaps(runtime)] = encodeContextCaps(current)
        }
    }

    suspend fun clearContextCap(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs -> removeContextCap(prefs, runtime, fileName) }
    }

    private fun removeContextCap(prefs: MutablePreferences, runtime: LocalRuntime, fileName: String) {
        val current = decodeContextCaps(prefs[Keys.contextCaps(runtime)]).toMutableMap()
        if (current.remove(fileName) == null) return
        if (current.isEmpty()) prefs.remove(Keys.contextCaps(runtime))
        else prefs[Keys.contextCaps(runtime)] = encodeContextCaps(current)
    }

    fun installedModelsFlow(runtime: LocalRuntime): Flow<Map<String, String>> =
        store.data.map { prefs ->
            val raw = prefs[installedModelsKey(runtime)]
            decodeInstalledMap(raw)
        }

    suspend fun installedModels(runtime: LocalRuntime): Map<String, String> =
        installedModelsFlow(runtime).first()

    suspend fun addInstalledModel(runtime: LocalRuntime, fileName: String, absolutePath: String) {
        store.edit { prefs ->
            val raw = prefs[installedModelsKey(runtime)]
            val current = decodeInstalledMap(raw).toMutableMap()
            current[fileName] = absolutePath
            prefs[installedModelsKey(runtime)] = json.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                current,
            )
        }
    }

    /** Observe the set of model filenames marked vision-unavailable for [runtime]. */
    fun visionUnavailableFlow(runtime: LocalRuntime): Flow<Set<String>> =
        store.data.map { prefs ->
            decodeStringSet(prefs[visionUnavailableKey(runtime)])
        }

    /** One-shot read. */
    suspend fun visionUnavailable(runtime: LocalRuntime): Set<String> =
        visionUnavailableFlow(runtime).first()

    /** True when [fileName] previously failed its vision-encoder init for [runtime]. */
    suspend fun isVisionUnavailable(runtime: LocalRuntime, fileName: String): Boolean =
        fileName in visionUnavailable(runtime)

    /** Mark [fileName] as vision-unavailable. Idempotent. */
    suspend fun setVisionUnavailable(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs ->
            val current = decodeStringSet(prefs[visionUnavailableKey(runtime)]).toMutableSet()
            if (current.add(fileName)) {
                prefs[visionUnavailableKey(runtime)] = json.encodeToString(
                    SetSerializer(String.serializer()),
                    current,
                )
            }
        }
    }

    /** Clear the vision-unavailable flag for [fileName]. Used by the settings "Re-try vision"
     *  affordance — after the user updates GPU drivers / changes ROM / moves the file. */
    suspend fun clearVisionUnavailable(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs ->
            val current = decodeStringSet(prefs[visionUnavailableKey(runtime)]).toMutableSet()
            if (current.remove(fileName)) {
                if (current.isEmpty()) {
                    prefs.remove(visionUnavailableKey(runtime))
                } else {
                    prefs[visionUnavailableKey(runtime)] = json.encodeToString(
                        SetSerializer(String.serializer()),
                        current,
                    )
                }
            }
        }
    }

    /** True when the user confirmed "load anyway" for [fileName] despite the memory guard. */
    suspend fun isOversizedAllowed(runtime: LocalRuntime, fileName: String): Boolean =
        fileName in decodeStringSet(
            store.data.first()[oversizedAllowedKey(runtime)],
        )

    /** Record the user's explicit "load anyway" for one file. */
    suspend fun setOversizedAllowed(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs ->
            val current = decodeStringSet(prefs[oversizedAllowedKey(runtime)]).toMutableSet()
            if (current.add(fileName)) {
                prefs[oversizedAllowedKey(runtime)] = json.encodeToString(
                    SetSerializer(String.serializer()),
                    current,
                )
            }
        }
    }

    /** Clear the "load anyway" bypass (e.g. after the user frees memory or deletes the file). */
    suspend fun clearOversizedAllowed(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs ->
            val current = decodeStringSet(prefs[oversizedAllowedKey(runtime)]).toMutableSet()
            if (current.remove(fileName)) {
                if (current.isEmpty()) {
                    prefs.remove(oversizedAllowedKey(runtime))
                } else {
                    prefs[oversizedAllowedKey(runtime)] = json.encodeToString(
                        SetSerializer(String.serializer()),
                        current,
                    )
                }
            }
        }
    }

    /**
     * Wipe the entire vision-unavailable set for [runtime] and return the number of
     * entries removed. Called once per app start by the app's local-runtime launch sweep so
     * the next inference can re-attempt GPU vision from scratch on every model the user
     * has installed. If the GPU vision encoder really is still broken on this device, the
     * runtime's text-only fallback in [LiteRtRuntime.ensureLoaded] re-stamps the relevant
     * file the moment it observes a fresh failure — so this wipe never strands the app in
     * a crash loop.
     */
    suspend fun clearAllVisionUnavailable(runtime: LocalRuntime): Int {
        var removed = 0
        store.edit { prefs ->
            val current = decodeStringSet(prefs[visionUnavailableKey(runtime)])
            removed = current.size
            if (current.isNotEmpty()) {
                prefs.remove(visionUnavailableKey(runtime))
            }
        }
        return removed
    }

    /**
     * Takes [fileName] out of [runtime]'s installed index together with every flag kept for it
     * ([forgetModelIn]): the same file name installed again starts with a fresh chance at vision,
     * the full context ladder, no "load anyway", and speeds learnt anew.
     */
    suspend fun removeInstalledModel(runtime: LocalRuntime, fileName: String) {
        store.edit { prefs -> forgetModelIn(prefs, runtime, fileName) }
    }
}

private const val TAG = "LocalRuntimePrefs"
