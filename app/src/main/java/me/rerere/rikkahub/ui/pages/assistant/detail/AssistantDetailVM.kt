package me.rerere.rikkahub.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.memory.MemoryEmbeddingService
import me.rerere.rikkahub.data.ai.memory.approximateTokens
import me.rerere.rikkahub.data.ai.selectMemories
import me.rerere.rikkahub.data.ai.memory.filterMemories
import me.rerere.rikkahub.data.ai.memory.sortMemories
import me.rerere.rikkahub.data.ai.memory.reviewCandidatesOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.data.model.keepingCrewTag
import me.rerere.rikkahub.data.model.withoutUnusedTags
import me.rerere.rikkahub.data.repository.MemoryConsolidationOutcome
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.SuspectedConflict
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val chatService: me.rerere.rikkahub.service.ChatService,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val conversationRepository: ConversationRepository,
    private val phoneLogDao: me.rerere.rikkahub.data.db.dao.PhoneLogDao,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    /**
     * Phase 9.6 - memory list controls.
     * [memoryScopeGlobal] is a page-level VIEW override: null follows the assistant's
     * useGlobalMemory setting; true/false pins the pool explicitly so the page's scope
     * switch works in both directions.
     */
    private val memoryScopeGlobal = MutableStateFlow<Boolean?>(null)
    private val memoryQuery = MutableStateFlow("")
    private val _selectedMemoryIds = MutableStateFlow<Set<Int>>(emptySet())

    private val effectiveScopeIsGlobal = combine(settingsStore.settingsFlow, memoryScopeGlobal) { settings, override ->
        override ?: (settings.assistants.find { it.id == assistantId }?.useGlobalMemory ?: false)
    }.distinctUntilChanged()

    /** Phase 9.6 - rows for the active scope, newest-updated first (no query applied). */
    private val scopeMemories: StateFlow<List<AssistantMemory>> = effectiveScopeIsGlobal
        .flatMapLatest { isGlobal ->
            if (isGlobal) {
                memoryRepository.getGlobalMemoriesFlow()
            } else {
                memoryRepository.getMemoriesOfAssistantFlow(assistantId.toString())
            }
        }
        .map { sortMemories(it) }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    /**
     * Wire-up round - typing is debounced once for both search modes, then when a query
     * exists and embeddings are configured the scope is ranked semantically; otherwise the
     * case-insensitive text filter runs (immediately, no provider call).
     */
    @OptIn(FlowPreview::class)
    private val memoryQuerySettled = memoryQuery.debounce(250)

    /**
     * Semantic search returns at most [MemoryRepository.SEMANTIC_SEARCH_LIMIT]
     * rows; when the cap is hit the page says so instead of silently dropping the rest.
     */
    private val _memorySearchTruncated = MutableStateFlow(false)
    val memorySearchTruncated: StateFlow<Boolean> = _memorySearchTruncated.asStateFlow()

    /** Phase 9.6 - the displayed list: semantic ranking when available, text filter otherwise. */
    val memories: StateFlow<List<AssistantMemory>> =
        combine(scopeMemories, memoryQuerySettled, effectiveScopeIsGlobal) { list, query, isGlobal ->
            Triple(list, query, isGlobal)
        }
            .mapLatest { (list, query, isGlobal) ->
                if (query.isBlank()) {
                    _memorySearchTruncated.value = false
                    filterMemories(list, query)
                } else {
                    val ranked = memoryRepository.searchMemoriesRanked(
                        assistantId = if (isGlobal) MemoryRepository.GLOBAL_MEMORY_ID else assistantId.toString(),
                        query = query,
                    )
                    if (ranked == null) {
                        _memorySearchTruncated.value = false
                        filterMemories(list, query)
                    } else {
                        _memorySearchTruncated.value = ranked.size >= MemoryRepository.SEMANTIC_SEARCH_LIMIT
                        ranked
                    }
                }
            }
            // Byte-decoding + cosine ranking must not run on the UI thread.
            .flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
            )

    /** Header stats: full scope count + ≈tokens injected per turn. */
    data class MemoryStats(val count: Int, val approxTokens: Int)

    val memoryStats: StateFlow<MemoryStats> = scopeMemories
        // The header must estimate what a turn actually injects, so the
        // store runs through the same capped selection the prompt uses.
        .map { MemoryStats(count = it.size, approxTokens = approximateTokens(selectMemories(it))) }
        // O(n) sort + cap-selection used to run on the UI thread.
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = MemoryStats(0, 0)
        )

    val memoryQueryText: StateFlow<String> = memoryQuery.asStateFlow()
    val memoryScopeIsGlobal: StateFlow<Boolean> = effectiveScopeIsGlobal.stateIn(
        scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = false
    )
    val selectedMemoryIds: StateFlow<Set<Int>> = _selectedMemoryIds.asStateFlow()

    /** Phase 9.6 - conversation titles for provenance rows (best-effort; blanks skipped). */
    val memorySourceTitles: StateFlow<Map<Int, String>> = scopeMemories
        .map { list -> list.mapNotNull { m -> m.sourceConversationId?.let { m.id to it } } }
        .distinctUntilChanged()
        .map { pairs ->
            // One batched title query instead of a full conversation load per row
            // (previously N conversation+message loads on the collector thread).
            if (pairs.isEmpty()) return@map emptyMap()
            val titleById = runCatching {
                conversationRepository.getTitlesByIds(pairs.map { it.second }.distinct())
            }.getOrDefault(emptyList()).associate { row -> row.id to row.title }
            pairs.mapNotNull { (memoryId, conversationId) ->
                titleById[conversationId]?.takeIf { it.isNotBlank() }?.let { memoryId to it }
            }.toMap()
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyMap()
        )

    fun setMemoryQuery(query: String) {
        memoryQuery.value = query
    }

    /** Flip the memory page between the assistant pool and the global pool. */
    fun toggleMemoryScope() {
        memoryScopeGlobal.value = !memoryScopeIsGlobal.value
    }

    fun toggleMemorySelection(id: Int) {
        _selectedMemoryIds.update { if (id in it) it - id else it + id }
    }

    fun clearMemorySelection() {
        _selectedMemoryIds.value = emptySet()
    }

    fun deleteSelectedMemories() {
        val ids = _selectedMemoryIds.value
        if (ids.isEmpty()) return
        viewModelScope.launch {
            var failed = 0
            ids.forEach { id ->
                runCatching { memoryRepository.deleteMemory(id = id) }
                    .onFailure {
                        failed++
                        Log.e(TAG, "Failed to delete memory $id", it)
                    }
            }
            _selectedMemoryIds.value = emptySet()
            // L7-F9 - a partial failure used to look identical to success (failed rows
            // silently dropped out of the selection).
            _memoryDeleteResult.value = (ids.size - failed) to failed
            // The profile shown beside the list may have lost what these said.
            _profileRevision.value++
        }
    }

    fun consumeMemoryDeleteResult() {
        _memoryDeleteResult.value = null
    }

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepository
        .listFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        viewModelScope.launch {
            val settings = settings.value
            settingsStore.update(
                settings = settings.copy(
                    // The crew members' tag is not his to rename or drop here.
                    assistantTags = keepingCrewTag(tags, settings.assistantTags)
                )
            )
            update(
                assistant.value.copy(
                    // A crew member stays in the hidden group, and nobody joins it here.
                    tags = me.rerere.rikkahub.data.model.keepingCrewMembership(tagIds, assistant.value.isCrewMember())
                )
            )
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
            cleanupUnusedTags()
        }
    }

    fun cleanupUnusedTags() {
        viewModelScope.launch {
            val settings = settings.value
            // Unknown tag ids leave the assistants, unused tags leave the list; the crew members'
            // tag stays on them (withoutUnusedTags).
            val cleaned = settings.withoutUnusedTags()
            if (cleaned !== settings) settingsStore.update(settings = cleaned)
        }
    }

    /**
     * Saves [assistant] as edited on its pages, through the same path as [updateAssistant]: a model
     * picked on a lead's Basic page reaches its crew members ([assistantsAfterEdit]).
     */
    fun update(assistant: Assistant) = save(assistant.id) { assistant }

    /**
     * Atomic transform-based update for the active assistant. Use this for any rapid
     * mutator (per-tool toggles, per-skill toggles, per-MCP toggles) where two taps in
     * quick succession would otherwise both snapshot the SAME stale Assistant from
     * `assistant.value` — last writer winning would silently drop the earlier toggle.
     *
     * The transform runs INSIDE [SettingsStore.update]'s mutex so concurrent calls
     * serialise; each transform sees the result of the previous one. Avatar / background
     * cleanup runs against the genuinely-prior assistant (read inside the lock).
     */
    fun updateAssistant(transform: (Assistant) -> Assistant) = save(assistantId, transform)

    private fun save(id: Uuid, transform: (Assistant) -> Assistant) {
        viewModelScope.launch {
            settingsStore.update { current ->
                val prior = current.assistants.firstOrNull { it.id == id }
                    ?: return@update current
                val next = transform(prior)
                checkAvatarDelete(old = prior, new = next) // 删除旧头像
                checkBackgroundDelete(old = prior, new = next) // 删除旧背景
                current.copy(assistants = assistantsAfterEdit(prior, next, current))
            }
        }
    }

    fun addMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            // Write to the pool the page is SHOWING: the scope switch is a
            // view override, and targeting useGlobalMemory only made a row added while
            // viewing the other pool vanish from the visible list.
            val memoryAssistantId = if (effectiveScopeIsGlobal.first()) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistantId.toString()
            }
            memoryRepository.addMemory(
                assistantId = memoryAssistantId,
                content = memory.content
            )
        }
    }

    fun updateMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            runCatching {
                // His own words now: the belief re-anchors on what he typed (memory plan 1.7).
                memoryRepository.updateContent(
                    id = memory.id,
                    content = memory.content,
                    provenance = me.rerere.rikkahub.data.ai.memory.belief.Provenance(
                        me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.OWNER,
                    ),
                )
            }.onFailure {
                // The record may have been deleted (e.g. by the memory tool) between opening
                // the editor and saving; don't crash the VM scope, the update is moot.
                Log.e(TAG, "Failed to update memory #${memory.id}", it)
            }
        }
    }

    /**
     * Memory plan 1.7 - "This is wrong", then his fix: the old text is recorded as contradicted by
     * him (one per day), then his words replace it as his own. The record is neutral (weight 0),
     * like [me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence.edited]: the belief now holds his
     * fix, which must not be doubted for what the old text said. The fix is saved even when the
     * evidence write fails.
     */
    fun correctMemory(old: AssistantMemory, fixed: AssistantMemory) {
        viewModelScope.launch {
            try {
                memoryRepository.beliefs?.addEvidence(
                    old.id,
                    me.rerere.rikkahub.data.ai.memory.belief.EvidenceInput(
                        polarity = 0,
                        channel = me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel.CONTRADICTION,
                        independenceKey = me.rerere.rikkahub.data.ai.memory.belief.EvidenceKeys.contradiction(
                            "owner-" + java.time.LocalDate.now(),
                        ),
                        weight = 0.0,
                        note = old.content.take(200),
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to record that memory #${old.id} was wrong", e)
            }
            try {
                memoryRepository.updateContent(
                    id = fixed.id,
                    content = fixed.content,
                    provenance = me.rerere.rikkahub.data.ai.memory.belief.Provenance(
                        me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.OWNER,
                    ),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to correct memory #${fixed.id}", e)
            }
        }
    }

    /** Memory round - pin/unpin; pinned rows lead recall and are exempt from the char budget. */
    fun setMemoryPinned(memory: AssistantMemory) {
        viewModelScope.launch {
            runCatching {
                memoryRepository.setPinned(id = memory.id, pinned = !memory.pinned)
            }.onFailure {
                Log.e(TAG, "Failed to pin memory #${memory.id}", it)
            }
        }
    }

    /** "Recently deleted" for the pool this page shows; null until first opened. */
    private val _memoryTrash = MutableStateFlow<List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>?>(null)
    val memoryTrash: StateFlow<List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>?> = _memoryTrash.asStateFlow()

    private fun currentMemoryScope(): String =
        if (memoryScopeIsGlobal.value) MemoryRepository.GLOBAL_MEMORY_ID else assistantId.toString()

    fun loadMemoryTrash() {
        viewModelScope.launch {
            _memoryTrash.value = runCatching { memoryRepository.recentlyDeleted(currentMemoryScope()) }
                .onFailure { Log.e(TAG, "Loading recently deleted memories failed", it) }
                .getOrDefault(emptyList())
        }
    }

    /** Brings a memory back from the bin; [onDone] gets whether it worked. */
    fun restoreMemoryFromTrash(trashId: Long, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = runCatching { memoryRepository.restoreFromTrash(trashId) != null }
                .onFailure { Log.e(TAG, "Restoring memory from the bin failed", it) }
                .getOrDefault(false)
            loadMemoryTrash()
            _profileRevision.value++
            onDone(ok)
        }
    }

    /** Memory round - one-shot duplicate cleanup; the outcome surfaces via the flow. */
    private val _memoryCleanupResult = MutableStateFlow<MemoryConsolidationOutcome?>(null)
    val memoryCleanupResult: StateFlow<MemoryConsolidationOutcome?> = _memoryCleanupResult.asStateFlow()

    /** True while a consolidation pass runs - the O(n^2) scan may take seconds. */
    private val _memoryCleanupRunning = MutableStateFlow(false)
    val memoryCleanupRunning: StateFlow<Boolean> = _memoryCleanupRunning.asStateFlow()

    // L7-F9 - deleted-to-failed counts for the bulk delete; the page shows them.
    private val _memoryDeleteResult = MutableStateFlow<Pair<Int, Int>?>(null)
    val memoryDeleteResult: StateFlow<Pair<Int, Int>?> = _memoryDeleteResult.asStateFlow()

    fun cleanupDuplicateMemories() {
        if (_memoryCleanupRunning.value) return
        viewModelScope.launch {
            _memoryCleanupRunning.value = true
            try {
                runCatching {
                    val scopeId = if (memoryScopeIsGlobal.value) {
                        MemoryRepository.GLOBAL_MEMORY_ID
                    } else {
                        assistantId.toString()
                    }
                    memoryRepository.consolidateDuplicates(scopeId)
                }.onSuccess {
                    _memoryCleanupResult.value = it
                }.onFailure {
                    Log.e(TAG, "Memory cleanup failed", it)
                }
            } finally {
                _memoryCleanupRunning.value = false
            }
        }
    }

    fun clearMemoryCleanupResult() {
        _memoryCleanupResult.value = null
    }

    /** Phase 9.4 - global post-turn memory extraction toggle (Settings-level). */
    fun setMemoryInsightsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryInsightsEnabled = enabled) }
        }
    }

    fun setMemoryRelevanceCheck(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryRelevanceCheck = enabled) }
        }
    }

    fun setMemoryExtractionEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryExtractionEnabled = enabled) }
        }
    }

    /** Memory SOTA program - include user-data tool results in post-turn extraction. */
    fun setMemoryExtractionFromToolsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryExtractionFromToolsEnabled = enabled) }
        }
    }

    /** Memory plan Batch 2 - learn from what he does (regenerations, edits, follow-through). */
    fun setMemorySayDo(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memorySayDo = enabled) }
        }
    }

    /** Memory plan Batch 2 - the daily self-check (hidden forecasts, scores only). */
    fun setMemorySurpriseLoop(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memorySurpriseLoop = enabled) }
        }
    }

    /** Memory plan Batch 4 - what Axon learned (habits, known mistakes) in every reply's system prompt. */
    fun setMemorySelfModel(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memorySelfModel = enabled) }
        }
    }

    /** Memory plan Batch 2 - the nightly app usage summary; the page turns it on only with Usage access. */
    fun setMemoryUsageSummary(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryUsageSummary = enabled) }
        }
    }

    /**
     * Memory plan Batch 2 - places visited. The setting is written first (the tracker checks it
     * before every write), then location updates start or stop. The page turns it on only once
     * "Allow all the time" location is granted.
     */
    fun setMemoryPlacesVisited(enabled: Boolean, context: android.content.Context) {
        val app = context.applicationContext
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryPlacesVisited = enabled) }
            try {
                if (enabled) {
                    if (!me.rerere.rikkahub.data.phone.PlaceVisitTracker.start(app)) {
                        Log.w(TAG, "places switch on, but location updates did not start (see PlaceVisitTracker)")
                    }
                } else {
                    me.rerere.rikkahub.data.phone.PlaceVisitTracker.stop(app)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "places tracker ${if (enabled) "start" else "stop"} failed", e)
            }
        }
    }

    private val _knownPlaces = MutableStateFlow<List<me.rerere.rikkahub.data.db.entity.KnownPlaceEntity>>(emptyList())

    /** Memory plan Batch 2 - the places Axon knows, most visited first (the Places sheet). */
    val knownPlaces: StateFlow<List<me.rerere.rikkahub.data.db.entity.KnownPlaceEntity>> = _knownPlaces.asStateFlow()

    fun loadKnownPlaces() {
        viewModelScope.launch(Dispatchers.IO) { placesAction("load") {} }
    }

    /** His name for a place; it wins over any looked-up label. */
    fun renameKnownPlace(placeKey: String, label: String) {
        val name = label.trim()
        if (name.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            placesAction("rename") {
                if (!me.rerere.rikkahub.data.phone.PlaceVisitTracker.renamePlace(phoneLogDao, placeKey, name)) {
                    Log.w(TAG, "places: rename found no place to name")
                }
            }
        }
    }

    /** Forgets a place and its visits. */
    fun forgetKnownPlace(placeKey: String) {
        _knownPlaces.update { places -> places.filterNot { it.placeKey == placeKey } }
        viewModelScope.launch(Dispatchers.IO) {
            placesAction("forget") { me.rerere.rikkahub.data.phone.PlaceVisitTracker.forgetPlace(phoneLogDao, placeKey) }
        }
    }

    /** Runs [action], then reloads the list; a failure is logged and the list shows what is stored. */
    private suspend fun placesAction(what: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "places: $what failed", e)
        }
        try {
            _knownPlaces.value = phoneLogDao.allPlaces()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "places: reading the list failed", e)
        }
    }

    /** Memory SOTA program - stale rows flagged for review (old, never served, unpinned). */
    val reviewCandidates: StateFlow<List<AssistantMemory>> =
        scopeMemories.map { rows -> reviewCandidatesOf(rows, System.currentTimeMillis()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Memory SOTA program - acknowledge a review candidate (snoozes it for 90 days). */
    fun markMemoryReviewed(id: Int) {
        viewModelScope.launch {
            runCatching { memoryRepository.markReviewed(id) }
                .onFailure { Log.w(TAG, "memory review acknowledge failed", it) }
            // Plan 1.6 - "Keep" on a review candidate is his confirmation (logged, never failing).
            me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence.confirmed(memoryRepository, id)
        }
    }

    /** Memory SOTA program - undo a delete: the row and its trail come back (new id). */
    fun undoDeleteMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            val scope = if (effectiveScopeIsGlobal.first()) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistantId.toString()
            }
            runCatching {
                memoryRepository.restoreDeleted(
                    scope,
                    memory,
                    entityIds = deletedEntityIds.remove(memory.id).orEmpty(),
                )
            }.onFailure { Log.w(TAG, "memory undo failed", it) }
            _profileRevision.value++
        }
    }

    /** Phase 9.4 - model used for extraction; DEFAULT_AUTO_MODEL_ID resolves via providers. */
    fun setMemoryExtractionModel(modelId: Uuid) {
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryExtractionModelId = modelId) }
        }
    }

    /** Wire-up round - embedding model for semantic recall (Auto = first EMBEDDING model). */
    fun setEmbeddingModel(modelId: Uuid) {
        viewModelScope.launch {
            settingsStore.update { it.copy(embeddingModelId = modelId) }
        }
    }

    /** Reindex outcome; "stored 0" and "no model resolves" must not read the same. */
    sealed interface ReindexResult {
        data class Indexed(val stored: Int) : ReindexResult
        data object NothingToDo : ReindexResult
        data object NoModel : ReindexResult
        data object Failed : ReindexResult
    }

    private val _reindexResult = MutableStateFlow<ReindexResult?>(null)

    /** Outcome of the most recent backfill tap; null until one has run. */
    val reindexResult: StateFlow<ReindexResult?> = _reindexResult.asStateFlow()

    /** Wire-up round - re-embed rows missing a vector or from a previous embedding model.
     * An empty batch and an unresolvable embedding model are surfaced
     * distinctly. The loop drains the store to completion (the old single
     * batch of 64 made a large store a tap-many-times chore and read the same as done). */
    fun reindexMemories() {
        viewModelScope.launch {
            val result = runCatching {
                if (memoryRepository.embeddingModelId() == null) {
                    ReindexResult.NoModel
                } else {
                    // 64 x 64 rows per tap is a safety ceiling; the loop exits as soon as a
                    // batch stores fewer rows than one full batch.
                    var stored = 0
                    var batches = 0
                    var failed = false
                    while (batches < 64) {
                        when (val outcome = memoryRepository.backfillEmbeddingsDetailed()) {
                            is me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.Stored -> {
                                stored += outcome.count
                                batches++
                                if (outcome.count < MemoryEmbeddingService.BACKFILL_BATCH) break
                            }
                            me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.NothingNeeded -> break
                            is me.rerere.rikkahub.data.ai.memory.EmbeddingGateway.BackfillOutcome.CallFailed -> {
                                failed = true
                                break
                            }
                        }
                    }
                    when {
                        // A provider failure is not "nothing to re-index".
                        failed && stored == 0 -> ReindexResult.Failed
                        stored > 0 -> ReindexResult.Indexed(stored)
                        else -> ReindexResult.NothingToDo
                    }
                }
            }.onFailure { android.util.Log.w("AssistantDetailVM", "memory reindex failed", it) }
                .getOrElse { ReindexResult.Failed }
            _reindexResult.value = result
        }
    }

    /** Entity links captured at delete time so undo can re-attach them;
     *  in-memory only (process death already loses the undo affordance itself). */
    private val deletedEntityIds = HashMap<Int, List<Long>>()

    fun deleteMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            // Capture BEFORE the delete: deleteMemoryWithRevision drops the
            // link rows, and the nightly prune then deletes the link-less entity rows.
            val linkedEntityIds = runCatching { memoryRepository.entityIdsForMemory(memory.id) }
                .onFailure { Log.w(TAG, "entity link capture failed", it) }
                .getOrDefault(emptyList())
            if (memoryRepository.deleteMemory(id = memory.id)) {
                deletedEntityIds[memory.id] = linkedEntityIds
            }
            // The profile on this page may have lost what it said.
            _profileRevision.value++
        }
    }

    // ---- "About the user" profile ----

    private val _profileRevision = MutableStateFlow(0)

    /** The profile row for the ACTIVE scope (null = never synthesized). */
    val userProfile: StateFlow<AssistantMemory?> =
        combine(effectiveScopeIsGlobal, _profileRevision) { isGlobal, _ -> isGlobal }
            .mapLatest { isGlobal ->
                memoryRepository.getUserProfile(
                    if (isGlobal) MemoryRepository.GLOBAL_MEMORY_ID else assistantId.toString(),
                )
            }
            .flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _profileRefreshing = MutableStateFlow(false)
    val profileRefreshing: StateFlow<Boolean> = _profileRefreshing.asStateFlow()

    /** Manual edit (also survives the daily synthesis, which refines the current text). */
    fun saveProfile(text: String) {
        viewModelScope.launch {
            val isGlobal = effectiveScopeIsGlobal.first()
            runCatching {
                memoryRepository.setUserProfile(
                    if (isGlobal) MemoryRepository.GLOBAL_MEMORY_ID else assistantId.toString(),
                    text,
                )
            }.onFailure { Log.w(TAG, "saveProfile failed", it) }
            _profileRevision.value++
        }
    }

    /** One cheap aux call through ChatService; the row reloads when it lands. */
    fun refreshProfile() {
        if (_profileRefreshing.value) return
        viewModelScope.launch {
            _profileRefreshing.value = true
            runCatching { chatService.refreshUserProfile(assistantId) }
                .onFailure { Log.w(TAG, "refreshProfile failed", it) }
            _profileRefreshing.value = false
            _profileRevision.value++
        }
    }

    /**
     * Memory SOTA program - on-demand conflict scan for the viewed scope. Null = not
     * scanned yet; a completed scan is the (possibly empty) list.
     */
    private val _conflicts = MutableStateFlow<List<SuspectedConflict>?>(null)
    val conflicts: StateFlow<List<SuspectedConflict>?> = _conflicts

    /** A failed scan must not read as "no conflicts". */
    private val _conflictScanFailed = MutableStateFlow(false)
    val conflictScanFailed: StateFlow<Boolean> = _conflictScanFailed

    fun checkConflicts() {
        viewModelScope.launch {
            val scope = if (effectiveScopeIsGlobal.first()) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistantId.toString()
            }
            val result = runCatching { memoryRepository.findSuspectedConflicts(scope) }
                .onFailure { Log.w(TAG, "conflict scan failed", it) }
            // Surface the failure instead of showing "none".
            // A null scan (no embedding service/model) is NOT "no
            // conflicts" either; both render as the failed state.
            val scan = result.getOrNull()
            _conflictScanFailed.value = result.isFailure || scan == null
            _conflicts.value = scan ?: emptyList()
        }
    }

    fun dismissConflicts() {
        _conflicts.value = null
    }

    /**
     * Memory SOTA program - resolve a suspected conflict: [survivor]'s row keeps its id but
     * takes [contentSource]'s text (the replaced text lands in the trail, reason "conflict");
     * the now-redundant row is removed.
     */
    fun resolveConflict(survivor: AssistantMemory, contentSource: AssistantMemory) {
        viewModelScope.launch {
            // The repository resolves the pair: survivor takes the newer text,
            // then tags/links merge and the loser's trail is re-pointed under one lock.
            runCatching {
                memoryRepository.resolveConflict(
                    survivorId = survivor.id,
                    sourceId = contentSource.id,
                    newContent = contentSource.content,
                )
            }.onFailure { Log.w(TAG, "conflict resolution failed", it) }
            // Drop only the RESOLVED pair from the queue; the
            // UI used to dismiss the whole list after one resolution, so every other
            // suspected pair silently vanished from the queue.
            _conflicts.update { current ->
                current
                    ?.filterNot { pair ->
                        (pair.older.id == survivor.id && pair.newer.id == contentSource.id) ||
                            (pair.older.id == contentSource.id && pair.newer.id == survivor.id)
                    }
                    ?.takeIf { it.isNotEmpty() }
            }
        }
    }

    fun checkAvatarDelete(old: Assistant, new: Assistant) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    fun checkBackgroundDelete(old: Assistant, new: Assistant) {
        val oldBackground = old.background
        val newBackground = new.background

        if (oldBackground != null && oldBackground != newBackground) {
            try {
                val oldUri = oldBackground.toUri()
                if (oldUri.scheme == "content" || oldUri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(oldUri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete background file: $oldBackground", e)
            }
        }
    }
}

/**
 * The assistants after his edit of [prior] to [next] on its pages, in one write.
 * - A model picked on a lead's Basic page reaches the crew members still on its old one
 *   ([withCrewFollowingLead]); it used to leave every helper on the old model. Request headers are
 *   saved as he typed them: a member stores only its own, and a lead's reach its members at request
 *   time ([me.rerere.rikkahub.data.model.requestHeadersOf]), a key rotated on its Request page too.
 * - A member's name and face reach every seat running as it ([withCrewSeatsFollowing]).
 */
internal fun assistantsAfterEdit(prior: Assistant, next: Assistant, settings: Settings): List<Assistant> {
    val replaced = settings.assistants.map { if (it.id == next.id) next else it }
    return withCrewSeatsFollowing(next, me.rerere.rikkahub.data.model.withCrewFollowingLead(prior, next, replaced))
}

/**
 * [assistants] after [edited] was saved here: when it is a crew member, every seat running as it
 * takes its name, look and colour in the same write, so the side panel, `@` and dispatch use the
 * name he gave it (a name another seat on that crew has stays as it was there).
 */
internal fun withCrewSeatsFollowing(edited: Assistant, assistants: List<Assistant>): List<Assistant> =
    if (!edited.isCrewMember()) {
        assistants
    } else {
        me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps.mirrorOntoSeats(
            assistants, edited.id, edited.name, edited.look, edited.accent,
        )
    }
