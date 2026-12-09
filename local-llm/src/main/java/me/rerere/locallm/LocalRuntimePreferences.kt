package me.rerere.locallm

import android.content.Context
import android.util.Log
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
 *  - per-model flags (vision unavailable, "load anyway", llama.cpp context ceilings).
 *
 * One DataStore instance, keyed on the [LocalRuntime]'s displayName so a future third runtime
 * doesn't need a schema migration.
 */
class LocalRuntimePreferences(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }

    private fun installedModelsKey(runtime: LocalRuntime) =
        stringPreferencesKey("installed_${runtime.displayName}")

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
    private fun oversizedAllowedKey(runtime: LocalRuntime) =
        stringPreferencesKey("oversized_allowed_${runtime.displayName}")

    /** Compiled-in SDK identifier. Bumped in lockstep with the dependency line in
     *  `local-llm/build.gradle.kts`. A mismatch with the persisted version triggers the
     *  one-shot invalidation in [runStartupResets]. */
    @Suppress("MemberVisibilityCanBePrivate")
    val currentSdkVersion: String = LITERTLM_SDK_VERSION

    /** Per-modelId last-known telemetry sample: prefill tok/s and decode tok/s. Stored as
     *  a JSON map: { modelId -> "prefillTps|decodeTps|specDecodingEngaged|sampledAtMs" }. */
    private fun perfTelemetryKey(runtime: LocalRuntime) =
        stringPreferencesKey("perf_telemetry_${runtime.displayName}")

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
        context.localRuntimeDataStore.data.map { decodePerfMap(it[perfTelemetryKey(runtime)]) }

    /** One-shot read of the perf sample for [modelId], if any. */
    suspend fun perfTelemetry(runtime: LocalRuntime, modelId: String): PerfSample? =
        perfTelemetryFlow(runtime).first()[modelId]

    /** Record the latest perf sample for [modelId]. Overwrites the prior sample for the
     *  same modelId; other models' samples are preserved. */
    suspend fun setPerfTelemetry(runtime: LocalRuntime, sample: PerfSample) {
        context.localRuntimeDataStore.edit { prefs ->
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
    data class SpeedSample(
        val prefillTokensPerSecond: Double,
        val decodeTokensPerSecond: Double,
        val fixedCostMs: Long,
        val samples: Int,
    )

    /**
     * The speed sample for [modelId] on [accelerator] with [threads] (llama.cpp's thread count;
     * LiteRT picks its own threads and keeps its samples under 0), or null before a turn taught
     * one.
     */
    suspend fun speedSample(runtime: LocalRuntime, modelId: String, accelerator: String, threads: Int): SpeedSample? =
        readSpeedSample(context.localRuntimeDataStore.data.first(), runtime, speedKey(modelId, accelerator, threads))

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
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.edit { prefs -> dropped = applyEngineBuild(prefs, runtime, engineBuild) }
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
        context.localRuntimeDataStore.edit { prefs ->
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

        internal fun speedKey(modelId: String, accelerator: String, threads: Int): String =
            "$modelId|$accelerator|$threads"

        /**
         * [previous] with one more turn folded in, or null when the turn teaches nothing: fewer
         * than [MIN_SPEED_SAMPLE_TOKENS] new tokens, or no prompt time measured. The first turns
         * are a plain average; from the fourth on the newest keeps [SPEED_WEIGHT]. A turn that
         * wrote too little to time leaves the reply speed as it was.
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
            if (previous == null) {
                return SpeedSample(prefill, decode ?: 0.0, fixed, samples = 1)
            }
            val weight = maxOf(SPEED_WEIGHT, 1.0 / (previous.samples + 1))
            fun blend(old: Double, new: Double): Double = old + (new - old) * weight
            return SpeedSample(
                prefillTokensPerSecond = blend(previous.prefillTokensPerSecond, prefill),
                decodeTokensPerSecond = when {
                    decode == null -> previous.decodeTokensPerSecond
                    previous.decodeTokensPerSecond <= 0.0 -> decode
                    else -> blend(previous.decodeTokensPerSecond, decode)
                },
                fixedCostMs = blend(previous.fixedCostMs.toDouble(), fixed.toDouble()).roundToLong(),
                samples = previous.samples + 1,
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
        context.localRuntimeDataStore.data.map { it[Keys.accelerator(runtime)] }

    /** Record what a load ran on. A load on the GPU also clears the last GPU start failure. */
    suspend fun setAccelerator(runtime: LocalRuntime, accel: String) {
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.data.map { decisionFrom(it, runtime) }

    suspend fun cpuDecision(runtime: LocalRuntime): CpuDecision = cpuDecisionFlow(runtime).first()

    /** The effective "run on the CPU", not just the user's switch (see [cpuDecisionFlow]). */
    suspend fun forceCpu(runtime: LocalRuntime): Boolean = cpuDecision(runtime).forceCpu

    /** The user's own switch. Nothing automatic writes it. */
    suspend fun setUserForceCpu(runtime: LocalRuntime, force: Boolean) {
        context.localRuntimeDataStore.edit { it[Keys.forceCpu(runtime)] = force }
    }

    /** The status line of the settings tile and the Doctor, computed when read. */
    fun acceleratorStatusFlow(runtime: LocalRuntime): Flow<AcceleratorStatus> =
        context.localRuntimeDataStore.data.map { prefs ->
            AcceleratorStatus(
                decision = decisionFrom(prefs, runtime),
                lastUsed = prefs[Keys.accelerator(runtime)],
                gpuInitFailure = GpuInitFailure.decode(prefs[Keys.gpuInitFailure(runtime)]),
            )
        }

    /** The launch sweep inferred a native GPU crash: record it, and raise the crash banner. */
    suspend fun recordGpuCrash(runtime: LocalRuntime, crash: InferredGpuCrash) {
        context.localRuntimeDataStore.edit { prefs ->
            prefs[Keys.gpuCrash(runtime)] = crash.encode()
            prefs[Keys.crashRecovery(runtime)] = crash.accelerator
        }
    }

    /** "Try GPU again", or the user turning the GPU on: forget the inferred crash, its banner
     *  and the last GPU start failure. The user's switch is not touched. */
    suspend fun clearGpuFallback(runtime: LocalRuntime) {
        context.localRuntimeDataStore.edit { prefs ->
            prefs.remove(Keys.gpuCrash(runtime))
            prefs.remove(Keys.crashRecovery(runtime))
            prefs.remove(Keys.gpuInitFailure(runtime))
        }
    }

    /** The GPU did not start on a load and the runtime fell back to the CPU in-process. */
    suspend fun setGpuInitFailure(runtime: LocalRuntime, failure: GpuInitFailure) {
        context.localRuntimeDataStore.edit { it[Keys.gpuInitFailure(runtime)] = failure.encode() }
    }

    /** The newest process exit an earlier launch sweep handled (0 when none). */
    suspend fun exitSweepWatermark(): Long =
        context.localRuntimeDataStore.data.first()[Keys.exitSweepWatermark] ?: 0L

    /** Move the handled-exit watermark forward; it never moves back. */
    suspend fun setExitSweepWatermark(timestampMs: Long) {
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.data.map { it[maxNumTokensOverrideKey(runtime)] }

    suspend fun maxNumTokensOverride(runtime: LocalRuntime): Int? =
        maxNumTokensOverrideFlow(runtime).first()

    suspend fun setMaxNumTokensOverride(runtime: LocalRuntime, value: Int?) {
        context.localRuntimeDataStore.edit { prefs ->
            if (value == null) prefs.remove(maxNumTokensOverrideKey(runtime))
            else prefs[maxNumTokensOverrideKey(runtime)] = value
        }
    }

    private fun maxNumTokensOverrideKey(runtime: LocalRuntime) =
        androidx.datastore.preferences.core.intPreferencesKey("max_tokens_${runtime.displayName}")

    /** Non-null while a GPU crash the launch sweep inferred has not been dismissed. Holds the
     *  accelerator that crashed so the banner can name it. Dismissing keeps the runtime on the
     *  CPU; "Try GPU again" clears both ([clearGpuFallback]). */
    fun crashRecoveryFlow(runtime: LocalRuntime): Flow<String?> =
        context.localRuntimeDataStore.data.map { it[Keys.crashRecovery(runtime)] }

    suspend fun clearCrashRecovery(runtime: LocalRuntime) {
        context.localRuntimeDataStore.edit { it.remove(Keys.crashRecovery(runtime)) }
    }

    /**
     * A context ceiling the launch sweep set for one llama.cpp model after Android stopped the
     * app for memory (or it crashed natively) while that model was loading at [failedContext]
     * tokens. The planner skips every size above [maxContext]. It lapses a week after the kill:
     * free memory changes, and one kill while the app sat in the background should not shrink
     * the model for good.
     */
    data class ContextCap(val maxContext: Int, val failedContext: Int, val atMs: Long) {
        fun isLive(nowMs: Long): Boolean = nowMs - atMs < TTL_MS

        companion object {
            const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000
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
            val parts = packed.split('|')
            if (parts.size != 3) return@mapNotNull null
            val max = parts[0].toIntOrNull() ?: return@mapNotNull null
            val failed = parts[1].toIntOrNull() ?: return@mapNotNull null
            val at = parts[2].toLongOrNull() ?: return@mapNotNull null
            fileName to ContextCap(max, failed, at)
        }.toMap()
    }

    private fun encodeContextCaps(caps: Map<String, ContextCap>): String =
        json.encodeToString(
            MapSerializer(String.serializer(), String.serializer()),
            caps.mapValues { (_, c) -> "${c.maxContext}|${c.failedContext}|${c.atMs}" },
        )

    fun contextCapsFlow(runtime: LocalRuntime): Flow<Map<String, ContextCap>> =
        context.localRuntimeDataStore.data.map { decodeContextCaps(it[Keys.contextCaps(runtime)]) }

    suspend fun contextCap(runtime: LocalRuntime, fileName: String): ContextCap? =
        contextCapsFlow(runtime).first()[fileName]

    suspend fun setContextCap(runtime: LocalRuntime, fileName: String, cap: ContextCap) {
        context.localRuntimeDataStore.edit { prefs ->
            val current = decodeContextCaps(prefs[Keys.contextCaps(runtime)]).toMutableMap()
            current[fileName] = cap
            prefs[Keys.contextCaps(runtime)] = encodeContextCaps(current)
        }
    }

    suspend fun clearContextCap(runtime: LocalRuntime, fileName: String) {
        context.localRuntimeDataStore.edit { prefs -> removeContextCap(prefs, runtime, fileName) }
    }

    private fun removeContextCap(prefs: MutablePreferences, runtime: LocalRuntime, fileName: String) {
        val current = decodeContextCaps(prefs[Keys.contextCaps(runtime)]).toMutableMap()
        if (current.remove(fileName) == null) return
        if (current.isEmpty()) prefs.remove(Keys.contextCaps(runtime))
        else prefs[Keys.contextCaps(runtime)] = encodeContextCaps(current)
    }

    fun installedModelsFlow(runtime: LocalRuntime): Flow<Map<String, String>> =
        context.localRuntimeDataStore.data.map { prefs ->
            val raw = prefs[installedModelsKey(runtime)]
            decodeInstalledMap(raw)
        }

    suspend fun installedModels(runtime: LocalRuntime): Map<String, String> =
        installedModelsFlow(runtime).first()

    suspend fun addInstalledModel(runtime: LocalRuntime, fileName: String, absolutePath: String) {
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.data.map { prefs ->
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
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.edit { prefs ->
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
            context.localRuntimeDataStore.data.first()[oversizedAllowedKey(runtime)],
        )

    /** Record the user's explicit "load anyway" for one file. */
    suspend fun setOversizedAllowed(runtime: LocalRuntime, fileName: String) {
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.edit { prefs ->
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
        context.localRuntimeDataStore.edit { prefs ->
            val current = decodeStringSet(prefs[visionUnavailableKey(runtime)])
            removed = current.size
            if (current.isNotEmpty()) {
                prefs.remove(visionUnavailableKey(runtime))
            }
        }
        return removed
    }

    suspend fun removeInstalledModel(runtime: LocalRuntime, fileName: String) {
        context.localRuntimeDataStore.edit { prefs ->
            val raw = prefs[installedModelsKey(runtime)]
            val current = decodeInstalledMap(raw).toMutableMap()
            current.remove(fileName)
            if (current.isEmpty()) {
                // Remove the key entirely rather than writing an empty JSON object; this keeps the
                // DataStore clean and makes the "no models installed" path symmetric with the
                // initial state (key absent == empty map via decodeInstalledMap).
                prefs.remove(installedModelsKey(runtime))
            } else {
                prefs[installedModelsKey(runtime)] = json.encodeToString(
                    MapSerializer(String.serializer(), String.serializer()),
                    current,
                )
            }
            // Also drop any vision-unavailable flag for this file. Reinstalling the same
            // filename on a new SDK / new ROM should get a fresh chance to load with vision.
            val visionRaw = prefs[visionUnavailableKey(runtime)]
            val visionSet = decodeStringSet(visionRaw).toMutableSet()
            if (visionSet.remove(fileName)) {
                if (visionSet.isEmpty()) {
                    prefs.remove(visionUnavailableKey(runtime))
                } else {
                    prefs[visionUnavailableKey(runtime)] = json.encodeToString(
                        SetSerializer(String.serializer()),
                        visionSet,
                    )
                }
            }
            // And its context ceiling: a reinstalled file starts from the full ladder again.
            removeContextCap(prefs, runtime, fileName)
        }
    }
}

private const val TAG = "LocalRuntimePrefs"
