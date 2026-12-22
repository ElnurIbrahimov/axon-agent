package me.rerere.rikkahub.ui.pages.setting.locallm

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.LITERT_PROVIDER_ID
import me.rerere.ai.provider.LLAMACPP_PROVIDER_ID
import me.rerere.llamacpp.ChatInProgressException
import me.rerere.llamacpp.LlamaCppCatalog
import me.rerere.llamacpp.LlamaCppLoadFacts
import me.rerere.llamacpp.LlamaCppLoadGuard
import me.rerere.llamacpp.LlamaCppProvider
import me.rerere.llamacpp.LlamaCppRuntime
import me.rerere.llamacpp.LoadedModel
import me.rerere.llamacpp.SpeedTestResult
import me.rerere.locallm.AcceleratorStatus
import me.rerere.locallm.CpuDecision
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtModelMetadata
import me.rerere.locallm.litert.LiteRtRuntime
import me.rerere.locallm.MemoryGuard
import me.rerere.locallm.ModelInstall
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.api.HuggingFaceAPI
import me.rerere.rikkahub.data.api.HuggingFaceModelSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.HfModelSearchResult
import okhttp3.OkHttpClient

/**
 * Drives the LiteRT provider configure pane inside the standard
 * SettingProviderDetailPage pipeline (tab 0).
 *
 * State is split into individual flows so ProviderConfigureLiteRT can observe
 * exactly what it needs:
 *  - [downloadProgress]: non-null while a download is running
 *  - [errorMessage]: non-null when the last action failed
 *  - [acceleratorStatus]: what LiteRT runs on and why
 *
 * The [runtime] parameter is what lets this single class drive both the LiteRT and
 * llama.cpp settings tiles: each call site supplies its own [LocalRuntime] and every flow
 * above fans out on it rather than hardcoding one runtime.
 */
class SettingLocalLlmViewModel(
    val runtime: LocalRuntime,
    private val context: Context,
    private val prefs: LocalRuntimePreferences,
    /** For "Try GPU again": the runtime's in-process CPU fallback and its crash markers. */
    private val liteRtRuntime: LiteRtRuntime,
    private val httpClient: OkHttpClient,
    private val settingsStore: SettingsStore,
    private val hfApi: HuggingFaceAPI,
    /** Whether a GGUF's chat template can think, read without loading the model (null: unreadable). Blocking. */
    private val llamaCppTemplateThinks: (String) -> Boolean? = { path ->
        org.koin.core.context.GlobalContext.get().get<me.rerere.llamacpp.LlamaCppRuntime>().templateSupportsThinking(path)
    },
    /** What an installed llama.cpp model's card shows about its load ([LlamaCppProvider.loadFacts]). */
    private val llamaCppLoadFacts: suspend (String) -> LlamaCppLoadFacts? = { modelId ->
        org.koin.core.context.GlobalContext.get().get<LlamaCppProvider>().loadFacts(modelId)
    },
    /** A speed test of an installed llama.cpp model ([LlamaCppProvider.testSpeed]). */
    private val llamaCppSpeedTest: suspend (String) -> SpeedTestResult = { modelId ->
        org.koin.core.context.GlobalContext.get().get<LlamaCppProvider>().testSpeed(modelId)
    },
    /** The model llama.cpp has loaded now ([LlamaCppRuntime.loadedModel]); read for llama.cpp only. */
    private val llamaCppLoadedModel: () -> StateFlow<LoadedModel?> = {
        org.koin.core.context.GlobalContext.get().get<LlamaCppRuntime>().loadedModel
    },
    /** Deletes a llama.cpp model under the provider's load lock ([LlamaCppProvider.deleteModel]). */
    private val llamaCppDelete: suspend (String, suspend () -> Unit) -> Unit = { modelId, delete ->
        org.koin.core.context.GlobalContext.get().get<LlamaCppProvider>().deleteModel(modelId, delete)
    },
    /** Tells llama.cpp saved prompt starts are on or off ([LlamaCppProvider.setSavedStarts]). */
    private val llamaCppSavedStarts: suspend (Boolean) -> Unit = { on ->
        org.koin.core.context.GlobalContext.get().get<LlamaCppProvider>().setSavedStarts(on)
    },
) : ViewModel() {

    data class Progress(val percent: Int, val bytesRead: Long, val totalBytes: Long?)

    private val _downloadProgress = MutableStateFlow<Progress?>(null)
    val downloadProgress: StateFlow<Progress?> = _downloadProgress.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _hfSearchResults = MutableStateFlow<List<HfModelSearchResult>>(emptyList())
    val hfSearchResults: StateFlow<List<HfModelSearchResult>> = _hfSearchResults.asStateFlow()

    private val _hfSearchInProgress = MutableStateFlow(false)
    val hfSearchInProgress: StateFlow<Boolean> = _hfSearchInProgress.asStateFlow()

    /** True once a search has come back with an answer, so "nothing found" is never said before
     *  one ran. */
    private val _hfSearchAnswered = MutableStateFlow(false)
    val hfSearchAnswered: StateFlow<Boolean> = _hfSearchAnswered.asStateFlow()

    /** Repo id the user tapped into, or null when the tile is showing search results.
     *  Non-null with [hfSelectedRepoFiles] still null means the file listing is loading. */
    private val _hfSelectedRepoId = MutableStateFlow<String?>(null)
    val hfSelectedRepoId: StateFlow<String?> = _hfSelectedRepoId.asStateFlow()

    private val _hfSelectedRepoFiles = MutableStateFlow<HuggingFaceModelSearch.FilesResult?>(null)
    val hfSelectedRepoFiles: StateFlow<HuggingFaceModelSearch.FilesResult?> = _hfSelectedRepoFiles.asStateFlow()

    // Tracks the in-flight coroutine for searchHuggingFace/selectHuggingFaceRepo so a stale
    // response from a superseded call can't land after a newer one and overwrite its result.
    private var hfSearchJob: Job? = null
    private var hfSelectRepoJob: Job? = null

    /** CPU or GPU, and why: the user's switch, a GPU crash detected at launch, or the device
     *  default. Starts at the device default rather than a hard-coded "CPU", so the switch
     *  does not show the wrong state while the store loads. */
    val cpuDecision: StateFlow<CpuDecision> = prefs.cpuDecisionFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), prefs.initialCpuDecision)

    /** The LiteRT status line: what the engine runs on and why (see [AcceleratorStatus]). */
    val acceleratorStatus: StateFlow<AcceleratorStatus?> = prefs.acceleratorStatusFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** llama.cpp models whose context was capped after Android stopped the app for memory
     *  while they loaded (the launch sweep sets these). One line each in the llama.cpp tile. */
    val contextCaps: StateFlow<Map<String, LocalRuntimePreferences.ContextCap>> =
        prefs.contextCapsFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Override for `EngineConfig.maxNumTokens`. null = use the per-model curated default
     *  from `LiteRtModelDefaults`. Persisted in `LocalRuntimePreferences`. */
    val maxNumTokensOverride: StateFlow<Int?> = prefs.maxNumTokensOverrideFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Non-null while a GPU crash detected at launch has not been dismissed; carries the
     *  accelerator that crashed so the UI banner can name it. Cleared via [dismissCrashRecovery]
     *  (the runtime stays on the CPU) or [tryGpuAgain]. */
    val crashRecoveryAccelerator: StateFlow<String?> = prefs.crashRecoveryFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Set of installed model filenames whose GPU vision encoder failed on this device.
     *  Surfaced in InstalledModelRow as a "Vision unavailable on this device — text-only"
     *  caption + a "Re-try vision" button that clears the flag so the next load attempts
     *  GPU vision again (useful after a GPU driver update). */
    val visionUnavailableSet: StateFlow<Set<String>> = prefs.visionUnavailableFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Last-known tok/s telemetry sample per model. Provider stamps a new sample after each
     *  successful stream. Settings renders "12.4 tok/s prefill · 2.7 tok/s decode" under the
     *  installed-model row; Doctor uses this to WARN when sustained decode tps is below the
     *  device's expected band. */
    val perfTelemetry: StateFlow<Map<String, LocalRuntimePreferences.PerfSample>> =
        prefs.perfTelemetryFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** llama.cpp's threads stay on the fast cores (the Advanced switch); a change applies at the next load. */
    val pinThreads: StateFlow<Boolean> = prefs.pinThreadsFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** llama.cpp checkpoints prompts (the Advanced switch); a change applies at the next load. */
    val checkpoints: StateFlow<Boolean> = prefs.checkpointsFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** llama.cpp saves and loads the start chats share (the Advanced switch); from the next message. */
    val savedStarts: StateFlow<Boolean> = prefs.savedStartsFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Every speed learnt for this runtime, by [LocalRuntimePreferences.speedKey]: each model on
     *  its processor and threads. */
    val speedSamples: StateFlow<Map<String, LocalRuntimePreferences.SpeedSample>> = prefs.speedSamplesFlow(runtime)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Bumped when something the cards show changed outside the flows below (a speed test's load). */
    private val loadFactsRefresh = MutableStateFlow(0)

    /** The model llama.cpp has loaded now; always null on the LiteRT tile. */
    private val loadedLlamaModel: StateFlow<LoadedModel?> =
        if (runtime == LocalRuntime.LlamaCpp) llamaCppLoadedModel() else MutableStateFlow(null)

    /** What the model llama.cpp has loaded holds in memory: a load gives it back before it reads a
     *  new one, so an install check counts it as free. */
    fun llamaCppReclaimableBytes(): Long = me.rerere.llamacpp.reclaimableBytes(loadedLlamaModel.value)

    /**
     * What each installed llama.cpp model's card shows about its load, by file name: the load it
     * has now, or the one it would get. Measured again when the installed models, the switches or
     * the ceilings change; a model the dry runs are still measuring is missing for that while.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val llamaCppLoadFactsByModel: StateFlow<Map<String, LlamaCppLoadFacts>> =
        if (runtime != LocalRuntime.LlamaCpp) {
            flowOf(emptyMap())
        } else {
            combine(
                prefs.installedModelsFlow(runtime),
                prefs.pinThreadsFlow(runtime),
                prefs.checkpointsFlow(runtime),
                prefs.contextCapsFlow(runtime),
                // A chat that loads or switches a model changes which card shows a loaded context.
                combine(loadFactsRefresh, loadedLlamaModel) { tick, loaded -> tick to loaded },
            ) { installed, _, _, _, _ -> installed.keys.sorted() }
                .mapLatest { files ->
                    files.mapNotNull { file ->
                        try {
                            llamaCppLoadFacts(file)?.let { file to it }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (e: Exception) {
                            android.util.Log.w("SettingLocalLlmVM", "could not size the load of $file", e)
                            null
                        }
                    }.toMap()
                }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Where a speed test stands for one model; null when none ran since the tile opened. */
    sealed interface SpeedTestState {
        val modelId: String

        data class Running(override val modelId: String) : SpeedTestState
        data class Done(override val modelId: String, val result: SpeedTestResult) : SpeedTestState

        /** A chat was replying on the model, so the test did not run. */
        data class Busy(override val modelId: String) : SpeedTestState
        data class Failed(override val modelId: String, val message: String) : SpeedTestState
    }

    private val _speedTest = MutableStateFlow<SpeedTestState?>(null)
    val speedTest: StateFlow<SpeedTestState?> = _speedTest.asStateFlow()
    private var speedTestJob: Job? = null

    /** Whether the provider is currently enabled in persisted settings. */
    val providerEnabled: StateFlow<Boolean> = settingsStore.settingsFlow
        .map { settings ->
            settings.providers.firstOrNull { it.id == providerIdForRuntime() }?.enabled ?: false
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** File names of every model currently registered on the provider. The catalog UI
     *  uses this to render an "Installed" badge instead of an Install button when the
     *  catalog entry's `modelFile` already lives in `provider.models` (modelId == file
     *  name in the LiteRT case). */
    val installedModelFiles: StateFlow<Set<String>> = settingsStore.settingsFlow
        .map { settings ->
            settings.providers.firstOrNull { it.id == providerIdForRuntime() }?.models?.map { it.modelId }?.toSet() ?: emptySet()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** The llama.cpp catalog entry `startDefaultDownload()` fetches: the smallest entry,
     *  since it's the one guaranteed to fit any device the memory guard would approve at
     *  all. [LlamaCppCatalog.ENTRIES] is ordered smallest-first. */
    private val defaultLlamaCppEntry = LlamaCppCatalog.ENTRIES.first()

    /**
     * The default model URL for the runtime.
     *
     * LiteRT default: litert-community/Qwen2.5-1.5B-Instruct — q8 multi-prefill variant
     * (~1.6 GB on disk). Public and ungated (Apache-2.0), and its chat template supports
     * tool calling, which the agent loop depends on.
     *
     * paulsp94/Qwen3.5-2B-LiteRT-LM was dropped: that model is packaged for a different
     * runtime version and throws FAILED_PRECONDITION: No KV cache inputs found.
     *
     * llama.cpp default: [defaultLlamaCppEntry] from the curated GGUF catalog.
     */
    private val defaultModelUrl: String = when (runtime) {
        LocalRuntime.LiteRT ->
            "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
        LocalRuntime.LlamaCpp -> defaultLlamaCppEntry.resolveUrl()
    }

    /**
     * Catalog checksum for the default model when the catalog
     * carries one (LiteRT's default is a hand-written URL with no catalog entry).
     */
    private val defaultModelSha256: String? = when (runtime) {
        LocalRuntime.LiteRT -> null
        LocalRuntime.LlamaCpp -> defaultLlamaCppEntry.sha256
    }

    /** Currently only LiteRT is wired; the helper exists so a future runtime can fan out
     *  by adding a `when` arm without touching every flow above. */
    private fun providerIdForRuntime(): kotlin.uuid.Uuid = when (runtime) {
        LocalRuntime.LiteRT -> LITERT_PROVIDER_ID
        LocalRuntime.LlamaCpp -> LLAMACPP_PROVIDER_ID
    }

    init {
        viewModelScope.launch {
            refreshFromDisk()
            dropUnrealReasoningOnce()
            migrateExistingModelMetadata()
        }
    }

    /** What a llama.cpp file's chat template says about thinking; null for LiteRT or a file it cannot read. */
    private suspend fun templateThinks(path: String): Boolean? {
        if (runtime != LocalRuntime.LlamaCpp) return null
        return try {
            withContext(Dispatchers.IO) { llamaCppTemplateThinks(path) }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (e: Exception) {
            android.util.Log.w("SettingLocalLlmVM", "could not read the chat template of $path", e)
            null
        }
    }

    /**
     * Once per install of this version: REASONING comes off every installed llama.cpp model whose
     * chat template cannot think (an imported file, or a catalog tag that was wrong). It only
     * removes; a template that could not be read keeps the mark (see [withoutUnrealReasoning]).
     */
    private suspend fun dropUnrealReasoningOnce() {
        if (runtime != LocalRuntime.LlamaCpp) return
        val marks = context.getSharedPreferences(LOCAL_MODEL_MARKS_PREFS, Context.MODE_PRIVATE)
        if (withContext(Dispatchers.IO) { marks.getBoolean(LLAMA_CPP_REASONING_CHECKED, false) }) return
        val targetId = providerIdForRuntime()
        val provider = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
            .providers.firstOrNull { it.id == targetId }
        val installed = prefs.installedModels(runtime)
        val changed = provider?.models.orEmpty()
            .filter { ModelAbility.REASONING in it.abilities }
            .mapNotNull { model ->
                val path = installed[model.modelId] ?: return@mapNotNull null
                withoutUnrealReasoning(model, templateThinks(path)).takeIf { it != model }
            }
        if (changed.isNotEmpty()) {
            updateMyProvider { p -> changed.fold(p) { next, model -> next.editModel(model) } }
            android.util.Log.i(
                "SettingLocalLlmVM",
                "dropUnrealReasoningOnce: ${changed.size} model(s) cannot think by their chat template",
            )
        }
        withContext(Dispatchers.IO) { marks.edit { putBoolean(LLAMA_CPP_REASONING_CHECKED, true) } }
    }

    /**
     * One-shot startup migration for users who installed LiteRT models BEFORE the
     * ability auto-detect landed. Walks the persisted [ProviderSetting.LiteRtLocal]
     * models list and adds (never removes) capabilities the catalog declares. Idempotent
     * — re-running finds nothing to change and exits without a write. Migration runs
     * each time Settings → LiteRT mounts; cheap (in-memory comparison + at most one
     * DataStore write).
     */
    private suspend fun migrateExistingModelMetadata() {
        val targetId = providerIdForRuntime()
        val provider = settingsStore.settingsFlow.value.providers
            .firstOrNull { it.id == targetId } ?: return
        if (provider.models.isEmpty()) return
        val originals = provider.models.toList()
        val installed = if (runtime == LocalRuntime.LlamaCpp) prefs.installedModels(runtime) else emptyMap()
        var anyChange = false
        val patched = originals.map { model ->
            val current = LiteRtModelMetadata.Capabilities(
                inputModalities = model.inputModalities,
                abilities = model.abilities,
            )
            var target = deriveLocalModelCapabilities(runtime, model.modelId)
            // A catalog tag adds REASONING to a llama.cpp model only when its chat template does
            // not say it cannot think: the tag alone would undo the install's check.
            if (ModelAbility.REASONING in target.abilities && ModelAbility.REASONING !in model.abilities &&
                installed[model.modelId]?.let { templateThinks(it) } == false
            ) {
                target = target.copy(abilities = target.abilities - ModelAbility.REASONING)
            }
            val merged = LiteRtModelMetadata.mergeAdditive(current, target)
            if (merged.inputModalities == model.inputModalities &&
                merged.abilities == model.abilities
            ) {
                model
            } else {
                anyChange = true
                model.copy(
                    inputModalities = merged.inputModalities,
                    abilities = merged.abilities,
                )
            }
        }
        if (!anyChange) return
        val changedCount = patched.indices.count { patched[it] != originals[it] }
        settingsStore.update { old ->
            old.copy(providers = old.providers.map { p ->
                if (p.id == targetId) {
                    var next = p
                    patched.forEach { newModel -> next = next.editModel(newModel) }
                    next
                } else p
            })
        }
        android.util.Log.i(
            "SettingLocalLlmVM",
            "migrateExistingModelMetadata: patched $changedCount model(s) to add catalog-declared abilities/modalities",
        )
    }

    private suspend fun refreshFromDisk() {
        val installed = prefs.installedModels(runtime)

        // Scan for stale HTML files or files with invalid magic bytes masquerading as model
        // binaries. HTML files land when a previous download received an HTML error page
        // (e.g. HF viewer URL). All-zero prefixes land from the old sparse-fill resume bug.
        val brokenFiles = installed.entries.filter { (fileName, path) ->
            runCatching {
                val f = java.io.File(path)
                if (!f.exists()) return@runCatching false
                f.inputStream().use { stream ->
                    val buf = ByteArray(64)
                    val n = stream.read(buf)
                    if (n <= 0) return@runCatching false
                    val sample = String(buf, 0, n, Charsets.UTF_8).trimStart().lowercase()
                    val isHtml = sample.startsWith("<!doctype") ||
                        sample.startsWith("<html") ||
                        sample.startsWith("<head") ||
                        sample.startsWith("<?xml")
                    if (isHtml) return@runCatching true
                    // Magic-byte check: file must look like a valid model for its extension.
                    val ext = fileName.substringAfterLast('.', "").lowercase()
                    !ModelInstall.isValidMagicForExtension(ext, buf.copyOf(n))
                }
            }.getOrDefault(false)
        }
        if (brokenFiles.isNotEmpty()) {
            for ((fileName, path) in brokenFiles) {
                ModelInstall.deleteModelFiles(path)
                prefs.removeInstalledModel(runtime, fileName)
                updateMyProvider { p ->
                    val modelToRemove = p.models.firstOrNull { it.modelId == fileName }
                    if (modelToRemove != null) p.delModel(modelToRemove) else p
                }
            }
            _errorMessage.value =
                "Removed ${brokenFiles.size} broken model file(s) (HTML response or invalid magic bytes). Re-download to retry."
            return
        }

        // brokenFiles was empty here (non-empty branch returned above), so use the already-read map.
        val finalInstalled = installed

        // Reconcile: any disk-side model that isn't in provider.models gets added.
        // Backfills downloads that landed before the persistence fix at commit 75ea6443.
        val targetId = providerIdForRuntime()
        val currentProvider = settingsStore.settingsFlow.value.providers.firstOrNull { it.id == targetId }
        if (currentProvider != null) {
            val knownModelIds = currentProvider.models.map { it.modelId }.toSet()
            val missing = finalInstalled.keys.filter { it !in knownModelIds }
            for (fileName in missing) {
                val caps = deriveLocalModelCapabilities(
                    runtime,
                    fileName,
                    templateThinks = finalInstalled[fileName]?.let { templateThinks(it) },
                )
                val model = Model(
                    modelId = fileName,
                    displayName = fileName,
                    inputModalities = caps.inputModalities,
                    abilities = caps.abilities,
                )
                updateMyProvider { provider -> provider.addModel(model) }
            }
        }
    }

    /** The user's own GPU switch on the LiteRT tile. Turning the GPU on is also a retry: it
     *  forgets an inferred crash, the last failed GPU start and this process's CPU fallback. */
    fun setForceCpu(force: Boolean) {
        viewModelScope.launch {
            prefs.setUserForceCpu(runtime, force)
            if (!force) forgetGpuFallback()
        }
    }

    /** "Try GPU again", offered whenever LiteRT runs on the CPU and the user did not choose it. */
    fun tryGpuAgain() {
        viewModelScope.launch {
            val decision = prefs.cpuDecision(runtime)
            forgetGpuFallback()
            // On a chip whose default is the CPU nothing was inferred: trying the GPU there
            // means choosing it.
            if (decision.forceCpu && decision.source == CpuDecision.Source.DEVICE_DEFAULT) {
                prefs.setUserForceCpu(runtime, false)
            }
        }
    }

    private suspend fun forgetGpuFallback() {
        prefs.clearGpuFallback(runtime)
        // The runtime's markers are written with commit(); keep that off the main thread.
        withContext(Dispatchers.IO) { liteRtRuntime.resetGpuFallback() }
    }

    /** Lift the context ceiling the launch sweep set for one llama.cpp model. */
    fun clearContextCap(fileName: String) {
        viewModelScope.launch { prefs.clearContextCap(runtime, fileName) }
    }

    /** The Advanced switch: llama.cpp's threads on the fast cores, or placed by Android. */
    fun setPinThreads(on: Boolean) {
        viewModelScope.launch { prefs.setPinThreads(runtime, on) }
    }

    /** The Advanced switch: prompt checkpoints on or off. */
    fun setCheckpoints(on: Boolean) {
        viewModelScope.launch { prefs.setCheckpoints(runtime, on) }
    }

    /**
     * The Advanced switch: saved prompt starts on or off. Off stops a generation under way from
     * loading or saving one, and deletes the ones saved once no generation runs.
     */
    fun setSavedStarts(on: Boolean) {
        viewModelScope.launch {
            prefs.setSavedStarts(runtime, on)
            llamaCppSavedStarts(on)
        }
    }

    /**
     * Runs a speed test of [modelId] ([LlamaCppProvider.testSpeed]); one at a time. Its result
     * lands in [speedTest], and its speeds in [speedSamples].
     */
    fun testSpeed(modelId: String) {
        if (_speedTest.value is SpeedTestState.Running) return
        _speedTest.value = SpeedTestState.Running(modelId)
        speedTestJob = viewModelScope.launch {
            try {
                _speedTest.value = try {
                    SpeedTestState.Done(modelId, llamaCppSpeedTest(modelId))
                } catch (busy: ChatInProgressException) {
                    SpeedTestState.Busy(modelId)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (e: Throwable) {
                    // A native library that cannot load fails with an Error (UnsatisfiedLinkError,
                    // ExceptionInInitializerError): reported like any failure, never a crash.
                    android.util.Log.w("SettingLocalLlmVM", "the speed test of $modelId failed", e)
                    SpeedTestState.Failed(modelId, e.message ?: e::class.simpleName.orEmpty())
                }
            } finally {
                // The test may have loaded the model, a stopped one included.
                loadFactsRefresh.value += 1
            }
        }
    }

    /** Stops a running speed test; it records nothing. */
    fun cancelSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        if (_speedTest.value is SpeedTestState.Running) _speedTest.value = null
    }

    /** Acknowledge the crash-recovery banner — clears the persisted notice so it
     *  doesn't show again on the next launch. */
    fun dismissCrashRecovery() {
        viewModelScope.launch { prefs.clearCrashRecovery(runtime) }
    }

    /** Set the max-context override. Pass null to clear and revert to the curated default. */
    fun setMaxNumTokensOverride(value: Int?) {
        viewModelScope.launch { prefs.setMaxNumTokensOverride(runtime, value) }
    }

    /** Clear the "vision unavailable" flag for [fileName] so the next inference attempts the
     *  GPU vision encoder again. Used by the "Re-try vision" button — the user opts back in
     *  after a GPU driver update or a ROM change. If the encoder fails again, the runtime
     *  will re-stamp the flag automatically. */
    fun retryVisionEncoder(fileName: String) {
        viewModelScope.launch { prefs.clearVisionUnavailable(runtime, fileName) }
    }

    /**
     * Mutates the LiteRtLocal ProviderSetting in the persisted settings store.
     * Identity is established by the stable provider ID constant, not by position.
     */
    private suspend fun updateMyProvider(transform: (ProviderSetting) -> ProviderSetting) {
        val targetId = providerIdForRuntime()
        settingsStore.update { old ->
            old.copy(providers = old.providers.map { p ->
                if (p.id == targetId) transform(p) else p
            })
        }
    }

    /**
     * The entry points below set [_downloadProgress] to a non-null placeholder
     * synchronously, before [viewModelScope.launch] ever suspends, and refuse to start a
     * second download while one is already in flight. The Install buttons in
     * `ProviderConfigure.kt` disable on `downloadProgress != null`, but that value used to
     * stay null until [ModelInstall.download]'s flow reached its first [ModelInstall.Progress.Started]
     * event - after the HTTP response headers arrive - leaving a window in which a fast
     * double-tap launched two concurrent downloads racing to write the same `.partial`
     * file. Setting the placeholder here closes that window at the moment the tap is
     * handled instead of once the network responds.
     */
    fun startDefaultDownload() {
        if (_downloadProgress.value != null) return
        _errorMessage.value = null
        _downloadProgress.value = Progress(0, 0L, null)
        viewModelScope.launch {
            val url = defaultModelUrl
            val mem = MemoryGuard.canLoad(context, modelFileBytes = estimatedSize(runtime))
            if (mem is MemoryGuard.Decision.TooLarge) {
                _downloadProgress.value = null
                _errorMessage.value = context.getString(
                    R.string.local_llm_insufficient_memory_format,
                    mem.requiredFreeBytes / 1_000_000,
                    mem.modelFileBytes / 1_000_000,
                    mem.availMemBytes / 1_000_000,
                )
                return@launch
            }
            executeDownload(url, defaultModelSha256)
        }
    }

    fun startManualDownload(url: String, expectedSha256: String? = null) {
        // Normalise HuggingFace blob URLs → resolve URLs before validation and download.
        // A user pasting the HF viewer URL (/blob/main/<file>) gets a 200 OK that returns
        // HTML, not the model binary. Normalising first makes both URL forms work.
        val normalizedUrl = ModelInstall.normalizeHuggingFaceUrl(url)
        if (!ModelInstall.isValidDownloadUrl(normalizedUrl)) {
            _errorMessage.value = context.getString(R.string.local_llm_invalid_url)
            return
        }
        if (_downloadProgress.value != null) return
        _errorMessage.value = null
        _downloadProgress.value = Progress(0, 0L, null)
        viewModelScope.launch { executeDownload(normalizedUrl, expectedSha256) }
    }

    /**
     * Search the public HuggingFace model API for GGUF repos matching [query]. Clears any
     * previously selected repo's file listing, since it belongs to the old search.
     */
    fun searchHuggingFace(query: String) {
        _errorMessage.value = null
        _hfSelectedRepoId.value = null
        _hfSelectedRepoFiles.value = null
        hfSearchJob?.cancel()
        hfSearchJob = viewModelScope.launch {
            _hfSearchInProgress.value = true
            HuggingFaceModelSearch.search(hfApi, query)
                .onSuccess {
                    _hfSearchResults.value = it
                    _hfSearchAnswered.value = true
                }
                .onFailure {
                    _hfSearchResults.value = emptyList()
                    // The error says what happened; "nothing found" would not be true.
                    _hfSearchAnswered.value = false
                    _errorMessage.value = context.getString(
                        R.string.local_llm_hf_search_failed_format,
                        it.message ?: it::class.simpleName ?: "",
                    )
                }
            _hfSearchInProgress.value = false
        }
    }

    /** List [repoId]'s `.gguf` files. A gated or private repo lands in [hfSelectedRepoFiles]
     *  as [HuggingFaceModelSearch.FilesResult.RequiresAccess]; see that type's doc for why
     *  this never shows up as a failed or hanging download instead. */
    fun selectHuggingFaceRepo(repoId: String) {
        _hfSelectedRepoId.value = repoId
        _hfSelectedRepoFiles.value = null
        hfSelectRepoJob?.cancel()
        hfSelectRepoJob = viewModelScope.launch {
            _hfSelectedRepoFiles.value = HuggingFaceModelSearch.listGgufFiles(hfApi, repoId)
        }
    }

    fun clearHuggingFaceSelection() {
        _hfSelectedRepoId.value = null
        _hfSelectedRepoFiles.value = null
    }

    /**
     * Install a file found via HuggingFace search, at the commit the repo stands at now so that an
     * interrupted download goes on with the next tap. An unfinished one of the same file goes on
     * from the commit it started at, also when the repo has a newer one. The placeholder is set
     * before the commit is looked up, so a double tap starts one download (see [startDefaultDownload]).
     */
    fun installFromHuggingFace(repoId: String, fileName: String) {
        if (_downloadProgress.value != null) return
        _errorMessage.value = null
        _downloadProgress.value = Progress(0, 0L, null)
        viewModelScope.launch {
            val unfinished = withContext(Dispatchers.IO) {
                val target = ModelInstall.targetFile(
                    ModelInstall.localModelsDir(context), runtime, ModelInstall.extractFileNameFromUrl(fileName),
                )
                ModelInstall.unfinishedDownloadUrl(target)
            }?.takeIf { HuggingFaceModelSearch.isPinnedFileOf(it, repoId, fileName) }
            executeDownload(unfinished ?: HuggingFaceModelSearch.pinnedUrl(hfApi, repoId, fileName))
        }
    }

    /**
     * Core download loop shared by [startDefaultDownload], [startManualDownload] and
     * [installFromHuggingFace].
     * Streams progress into [_downloadProgress], registers the finished file in
     * [LocalRuntimePreferences] and the provider's models list, then calls [refreshFromDisk].
     */
    private suspend fun executeDownload(url: String, expectedSha256: String? = null) {
        val fileName = ModelInstall.extractFileNameFromUrl(url)
        val baseDir = ModelInstall.localModelsDir(context)
        val target = ModelInstall.targetFile(baseDir, runtime, fileName)
        // Belt-and-braces against any future throw from inside the flow layers we
        // don't fully control (OkHttp interceptors, Coroutine cancellation racing the
        // socket close, ...). The flow itself catches IOException and emits Progress.Failed,
        // but a CancellationException or RuntimeException from a deeper layer would
        // propagate through .collect{} to this Main-context coroutine and crash the
        // process. Treat any non-cancellation throw as a download failure.
        try {
            collectDownloadProgress(url, fileName, target, expectedSha256)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // Cancellation is normal — user navigated away or hit Cancel. Don't surface.
            _downloadProgress.value = null
            throw cancel
        } catch (t: Throwable) {
            android.util.Log.w("LocalLlmVM", "Uncaught download failure", t)
            _downloadProgress.value = null
            _errorMessage.value = "Download failed: ${t::class.simpleName}: ${t.message ?: ""}"
        }
    }

    private suspend fun collectDownloadProgress(
        url: String,
        fileName: String,
        target: java.io.File,
        expectedSha256: String?,
    ) {
        collectInstallProgress(fileName, ModelInstall.download(httpClient, url, target, expectedSha256))
    }

    /**
     * Shared progress + registration handling for both [collectDownloadProgress] (HTTP
     * fetch) and the SAF import in [installPickedFile] (local stream copy) — both emit the
     * same [ModelInstall.Progress] events, so a completed one is registered identically:
     * [fileName] lands in [prefs] and the provider's models the same way a completed
     * download always has.
     */
    private suspend fun collectInstallProgress(fileName: String, progress: Flow<ModelInstall.Progress>) {
        progress.collect { p ->
            when (p) {
                is ModelInstall.Progress.Started ->
                    _downloadProgress.value = Progress(0, 0L, p.totalBytes)
                is ModelInstall.Progress.Tick -> {
                    val total = p.totalBytes
                    val pct = if (total != null && total > 0)
                        ((p.bytesRead * 100) / total).toInt() else 0
                    _downloadProgress.value = Progress(pct, p.bytesRead, total)
                }
                is ModelInstall.Progress.Done -> {
                    _downloadProgress.value = null
                    prefs.addInstalledModel(runtime, fileName, p.file.absolutePath)
                    val caps = deriveLocalModelCapabilities(
                        runtime,
                        fileName,
                        templateThinks = templateThinks(p.file.absolutePath),
                    )
                    val model = Model(
                        modelId = fileName,
                        displayName = fileName,
                        inputModalities = caps.inputModalities,
                        abilities = caps.abilities,
                    )
                    updateMyProvider { provider -> registerInstalledModel(provider, model) }
                    // Enable the provider automatically after the first successful install.
                    updateMyProvider(::enableAfterFirstDownload)
                    refreshFromDisk()
                }
                is ModelInstall.Progress.Failed -> {
                    _downloadProgress.value = null
                    _errorMessage.value = p.cause.message.orEmpty()
                }
            }
        }
    }

    /**
     * Import a model file the user already has on-device, picked via the SAF file picker on
     * the settings tile. Copies [inputStream] into [ModelInstall.targetFile] for [fileName],
     * validating it against [expectedExtensionForRuntime] the same way a downloaded file is
     * validated, then registers it exactly like [collectDownloadProgress] does on success.
     */
    fun installPickedFile(inputStream: java.io.InputStream, fileName: String) {
        if (_downloadProgress.value != null) {
            try {
                inputStream.close()
            } catch (e: java.io.IOException) {
                android.util.Log.w("LocalLlmVM", "closing a refused import failed", e)
            }
            return
        }
        _errorMessage.value = null
        // Shown at once, as a download's is: a multi-gigabyte copy starts with no event for seconds.
        _downloadProgress.value = Progress(0, 0L, null)
        viewModelScope.launch {
            // The document provider's DISPLAY_NAME is untrusted input, so it gets reduced
            // to a bare file name the same way extractFileNameFromUrl() does for downloads,
            // before it ever reaches ModelInstall.targetFile()/prefs/Model.modelId. Without
            // this, a crafted DISPLAY_NAME containing '/' or '..' segments could write
            // outside local-models/llamacpp/ or store a path where a bare file name is
            // required.
            val safeFileName = fileName.substringAfterLast('/')
            if (safeFileName.isBlank() || safeFileName == "." || safeFileName == "..") {
                runCatching { inputStream.close() }
                _downloadProgress.value = null
                _errorMessage.value = "Import failed: invalid file name from picker: $fileName"
                return@launch
            }
            val baseDir = ModelInstall.localModelsDir(context)
            val target = ModelInstall.targetFile(baseDir, runtime, safeFileName)
            try {
                collectInstallProgress(
                    safeFileName,
                    ModelInstall.copyFromStream(
                        input = inputStream,
                        target = target,
                        totalBytes = null,
                        expectedExtension = expectedExtensionForRuntime(),
                    ),
                )
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                // Cancellation is normal — user navigated away. Don't surface as an error.
                _downloadProgress.value = null
                throw cancel
            } catch (t: Throwable) {
                android.util.Log.w("LocalLlmVM", "Uncaught import failure", t)
                _downloadProgress.value = null
                _errorMessage.value = "Import failed: ${t::class.simpleName}: ${t.message ?: ""}"
            }
        }
    }

    /** The file extension a picked-file import must carry the right magic bytes for. */
    private fun expectedExtensionForRuntime(): String = when (runtime) {
        LocalRuntime.LiteRT -> "litertlm"
        LocalRuntime.LlamaCpp -> "gguf"
    }

    fun clearError() {
        _errorMessage.value = null
    }

    /**
     * Delete an installed model file from disk and remove it from the provider's model list.
     * Handles the full cleanup: disk file, a leftover partial download and the digest its install
     * pinned ([ModelInstall.deleteModelFiles]), every flag LocalRuntimePreferences keeps for it
     * (its ceiling, speeds and telemetry included), llama.cpp's load-guard marker and saved prompt
     * starts, provider.models.
     */
    fun deleteModel(fileName: String) {
        viewModelScope.launch {
            val removeFileAndFlags: suspend () -> Unit = {
                val installed = prefs.installedModels(runtime)
                val path = installed[fileName]
                if (path != null) {
                    withContext(Dispatchers.IO) { ModelInstall.deleteModelFiles(path) }
                }
                prefs.removeInstalledModel(runtime, fileName)
                // A load of it that was in progress when the app last died must not cap a file that is gone.
                if (runtime == LocalRuntime.LlamaCpp) {
                    withContext(Dispatchers.IO) { LlamaCppLoadGuard(context).forget(fileName) }
                }
            }
            if (runtime == LocalRuntime.LlamaCpp) {
                // Under the provider's load lock: unloaded first if it is the model loaded, and
                // never while a chat is replying.
                try {
                    llamaCppDelete(fileName, removeFileAndFlags)
                } catch (busy: ChatInProgressException) {
                    _errorMessage.value = context.getString(R.string.local_llm_llamacpp_delete_busy)
                    return@launch
                }
            } else {
                removeFileAndFlags()
            }
            updateMyProvider { p ->
                val modelToRemove = p.models.firstOrNull { it.modelId == fileName }
                if (modelToRemove != null) p.delModel(modelToRemove) else p
            }
            _errorMessage.value = null
        }
    }

    /**
     * Update the display name shown in the chat model picker.
     * Does NOT change modelId or the on-disk filename — the file lookup stays intact.
     */
    fun renameModel(modelId: String, newDisplayName: String) {
        if (newDisplayName.isBlank()) return
        viewModelScope.launch {
            updateMyProvider { p ->
                val current = p.models.firstOrNull { it.modelId == modelId }
                    ?: return@updateMyProvider p
                p.editModel(current.copy(displayName = newDisplayName.trim()))
            }
        }
    }

    private fun estimatedSize(rt: LocalRuntime): Long = when (rt) {
        // Gallery allowlist sizeInBytes = 1_597_931_520 (~1.49 GB) + 200 MB safety pad.
        LocalRuntime.LiteRT -> 1_800_000_000L
        // The real byte size of defaultLlamaCppEntry, straight from the verified catalog.
        LocalRuntime.LlamaCpp -> defaultLlamaCppEntry.sizeBytes
    }
}

/**
 * Auto-enable transform applied after a model download completes: local-runtime provider
 * settings (LiteRT, llama.cpp) flip to `enabled = true` so the just-downloaded model becomes
 * usable without a second trip to Settings. Everything else (cloud providers, AICore) passes
 * through unchanged — this only ever runs against the provider identified by
 * [SettingLocalLlmViewModel.providerIdForRuntime], but stays a total function over
 * [ProviderSetting] so it's directly unit-testable.
 */
internal fun enableAfterFirstDownload(provider: ProviderSetting): ProviderSetting = when (provider) {
    is ProviderSetting.LiteRtLocal -> provider.copy(enabled = true)
    is ProviderSetting.LlamaCppLocal -> provider.copy(enabled = true)
    else -> provider
}

/**
 * Registers a just-installed local model on [provider], shared by both the download and the
 * SAF file-import routes through [SettingLocalLlmViewModel.collectInstallProgress]. [addModel]
 * is a plain list append with no dedup, so calling it unconditionally for a file name that
 * already has a registered [Model] would leave two entries carrying the same `modelId` but
 * different [Model.id]s — the older one an unreachable ghost that [Model.id]-keyed deletion
 * can never clean up. When an existing model already has [model]'s `modelId`, this updates
 * that entry in place (keeping its [Model.id] so [ProviderSetting.editModel] finds it) instead
 * of appending a second one.
 */
internal fun registerInstalledModel(provider: ProviderSetting, model: Model): ProviderSetting {
    val existing = provider.models.firstOrNull { it.modelId == model.modelId }
    return if (existing != null) {
        provider.editModel(model.copy(id = existing.id))
    } else {
        provider.addModel(model)
    }
}

/**
 * Runtime-aware capability derivation for a just-installed or freshly-reconciled model
 * file, shared by [SettingLocalLlmViewModel.migrateExistingModelMetadata],
 * [SettingLocalLlmViewModel.refreshFromDisk]'s reconcile step, and the post-download
 * registration path. LiteRT routes through the catalog-driven
 * [LiteRtModelMetadata.deriveCapabilities]. llama.cpp has no per-file config table and no
 * vision support in this build (vision is a spec non-goal), so it always reports TEXT-only
 * input; TOOL and REASONING come from a matching [LlamaCppCatalog] entry's tags when the
 * file is a catalog pick. A file that isn't in the catalog (e.g. a manually installed GGUF)
 * still gets TOOL — the same "assume tool-tuned" fallback LiteRT applies to files outside
 * its own catalog. [templateThinks] is what the GGUF's own chat template says about thinking:
 * when it could be read, it decides REASONING over the catalog tag (an imported file that thinks
 * gets it, a tag the template contradicts does not).
 */
internal fun deriveLocalModelCapabilities(
    runtime: LocalRuntime,
    fileName: String,
    templateThinks: Boolean? = null,
): LiteRtModelMetadata.Capabilities = when (runtime) {
    LocalRuntime.LiteRT -> LiteRtModelMetadata.deriveCapabilities(fileName)
    LocalRuntime.LlamaCpp -> {
        val tags = LlamaCppCatalog.ENTRIES.firstOrNull { it.file == fileName }?.tags.orEmpty()
        LiteRtModelMetadata.Capabilities(
            inputModalities = listOf(Modality.TEXT),
            abilities = buildList {
                add(ModelAbility.TOOL)
                if (templateThinks ?: ("thinking" in tags)) add(ModelAbility.REASONING)
            },
        )
    }
}

/**
 * The one-time check of an installed llama.cpp model: REASONING comes off when its chat template
 * cannot think ([templateThinks] false). Unknown (null) keeps the mark, and nothing is ever added.
 */
internal fun withoutUnrealReasoning(model: Model, templateThinks: Boolean?): Model =
    if (templateThinks == false && ModelAbility.REASONING in model.abilities) {
        model.copy(abilities = model.abilities - ModelAbility.REASONING)
    } else {
        model
    }

/** App preferences for one-time passes over the installed local models. */
private const val LOCAL_MODEL_MARKS_PREFS = "local_model_marks"

/** Set once the installed llama.cpp models' REASONING marks were checked against their templates. */
private const val LLAMA_CPP_REASONING_CHECKED = "llamacpp_reasoning_checked_v1"
