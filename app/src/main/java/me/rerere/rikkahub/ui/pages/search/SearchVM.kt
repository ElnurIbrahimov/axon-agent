package me.rerere.rikkahub.ui.pages.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.LightConversationEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.files.FileHit
import me.rerere.rikkahub.data.files.FileSearchService
import me.rerere.rikkahub.data.db.dao.ArtifactSummary
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import kotlin.uuid.Uuid

private const val SORT_ORDER_PREF_KEY = "search_page_sort_order"

enum class MessageSearchScope {
    CURRENT_ASSISTANT,
    ALL_ASSISTANTS,
}

/** SOTA round - unified surface: which arms the search page queries and shows. */
enum class SearchResultKind {
    ALL,
    MESSAGES,
    MEMORIES,
    CHATS,
    SKILLS,
    JOBS,
    RUNS,
    FILES,
    ARTIFACTS,
}

private data class SearchRequest(
    val query: String,
    val sort: MessageSearchSort,
    val scope: MessageSearchScope,
    val assistantId: Uuid?,
    val debounce: Boolean,
)

class SearchVM(
    private val context: Application,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val skillManager: SkillManager,
    private val scheduledJobRepository: ScheduledJobRepository,
    private val agentRunRepository: AgentRunRepository,
    private val artifactRepository: ArtifactRepository,
) : ViewModel() {
    private val searchRequests = Channel<SearchRequest>(Channel.CONFLATED)
    private var currentAssistantId: Uuid? = null

    var searchQuery by mutableStateOf("")
        private set
    var searchScope by mutableStateOf(MessageSearchScope.CURRENT_ASSISTANT)
        private set
    var sortOrder by mutableStateOf(
        runCatching {
            MessageSearchSort.valueOf(
                context.readStringPreference(SORT_ORDER_PREF_KEY, MessageSearchSort.RELEVANCE.name)!!
            )
        }.getOrDefault(MessageSearchSort.RELEVANCE)
    )
        private set
    var results by mutableStateOf<List<MessageSearchResult>>(emptyList())
        private set
    var resultKind by mutableStateOf(SearchResultKind.ALL)
        private set
    var memoryResults by mutableStateOf<List<AssistantMemory>>(emptyList())
        private set
    var chatResults by mutableStateOf<List<LightConversationEntity>>(emptyList())
        private set
    var skillResults by mutableStateOf<List<SkillMetadata>>(emptyList())
        private set
    var jobResults by mutableStateOf<List<ScheduledJobEntity>>(emptyList())
        private set
    var runResults by mutableStateOf<List<AgentRun>>(emptyList())
        private set
    var fileResults by mutableStateOf<List<FileHit>>(emptyList())
        private set
    var artifactResults by mutableStateOf<List<ArtifactSummary>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isRebuilding by mutableStateOf(false)
        private set
    var rebuildProgress by mutableStateOf(0 to 0)
        private set

    init {
        viewModelScope.launch {
            searchRequests.receiveAsFlow().collectLatest { request -> performSearch(request) }
        }
        viewModelScope.launch {
            settingsStore.settingsFlow
                .map { it.getCurrentAssistant().id }
                .distinctUntilChanged()
                .collect { assistantId ->
                    currentAssistantId = assistantId
                    if (searchScope == MessageSearchScope.CURRENT_ASSISTANT) {
                        search()
                    }
                }
        }
    }

    fun onQueryChange(query: String) {
        searchQuery = query
        requestSearch(debounce = true)
    }

    fun onScopeChange(scope: MessageSearchScope) {
        if (searchScope == scope) return
        searchScope = scope
        search()
    }

    fun onSortChange(sort: MessageSearchSort) {
        if (sortOrder == sort) return
        sortOrder = sort
        context.writeStringPreference(SORT_ORDER_PREF_KEY, sort.name)
        search()
    }

    fun onResultKindChange(kind: SearchResultKind) {
        if (resultKind == kind) return
        resultKind = kind
        search()
    }

    fun search() {
        requestSearch()
    }

    private fun requestSearch(debounce: Boolean = false) {
        val assistantId = when (searchScope) {
            MessageSearchScope.CURRENT_ASSISTANT -> currentAssistantId
            MessageSearchScope.ALL_ASSISTANTS -> null
        }
        searchRequests.trySend(
            SearchRequest(
                query = searchQuery,
                sort = sortOrder,
                scope = searchScope,
                assistantId = assistantId,
                debounce = debounce,
            )
        )
    }

    fun rebuildIndex() {
        viewModelScope.launch {
            isRebuilding = true
            rebuildProgress = 0 to 0
            try {
                conversationRepo.rebuildAllIndexes { current, total ->
                    rebuildProgress = current to total
                }
            } finally {
                isRebuilding = false
            }
        }
    }

    private fun clearResults() {
        results = emptyList()
        memoryResults = emptyList()
        chatResults = emptyList()
        skillResults = emptyList()
        jobResults = emptyList()
        runResults = emptyList()
        fileResults = emptyList()
        artifactResults = emptyList()
    }

    private suspend fun performSearch(request: SearchRequest) {
        if (request.query.isBlank() ||
            (request.scope == MessageSearchScope.CURRENT_ASSISTANT && request.assistantId == null)
        ) {
            clearResults()
            return
        }
        isLoading = true
        try {
            if (request.debounce) delay(300L)
            // Cleared after the pause, not at each keystroke (the list flashed empty while
            // typing); artifacts are cleared too (a new query showed the last query's files).
            clearResults()
            val query = request.query
            val assistantFilter = request.assistantId?.toString()
            val kind = resultKind
            coroutineScope {
                val messages = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.MESSAGES) {
                        conversationRepo.searchMessages(query, request.sort, request.assistantId)
                    } else {
                        emptyList()
                    }
                }
                val memories = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.MEMORIES) {
                        searchMemories(query)
                    } else {
                        emptyList()
                    }
                }
                val chats = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.CHATS) {
                        conversationRepo.searchConversationsByTitle(query, assistantFilter)
                    } else {
                        emptyList()
                    }
                }
                val skills = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.SKILLS) {
                        searchSkills(query)
                    } else {
                        emptyList()
                    }
                }
                val jobs = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.JOBS) {
                        runCatching { scheduledJobRepository.search(query, 30) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
                val runs = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.RUNS) {
                        agentRunRepository.search(query, 30)
                    } else {
                        emptyList()
                    }
                }
                val files = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.FILES) {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                FileSearchService.search(query, FileSearchService.defaultRoots(context))
                            }.getOrDefault(emptyList())
                        }
                    } else {
                        emptyList()
                    }
                }
                val artifacts = async {
                    if (kind == SearchResultKind.ALL || kind == SearchResultKind.ARTIFACTS) {
                        runCatching { artifactRepository.searchSummaries(query, 30) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
                results = messages.await()
                memoryResults = memories.await()
                chatResults = chats.await()
                skillResults = skills.await()
                jobResults = jobs.await()
                runResults = runs.await()
                fileResults = files.await()
                artifactResults = artifacts.await()
            }
        } finally {
            isLoading = false
        }
    }

    /** SOTA round - memories arm: same pool the assistant recalls from, semantic + lexical. */
    private suspend fun searchMemories(query: String): List<AssistantMemory> {
        return runCatching {
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.getCurrentAssistant()
            val pool = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            memoryRepository.searchForTool(pool, query, 20)
        }.getOrDefault(emptyList())
    }

    /** SOTA round - skills arm: name/description match over the installed skill set. */
    private suspend fun searchSkills(query: String): List<SkillMetadata> = withContext(Dispatchers.Default) {
        runCatching {
            skillManager.listSkills()
                .filter {
                    it.name.contains(query, ignoreCase = true) ||
                        it.description.contains(query, ignoreCase = true)
                }
                .take(20)
        }.getOrDefault(emptyList())
    }

    /** Full artifact row for opening a search hit (gallery parity). */
    suspend fun artifactFor(id: String): ArtifactEntity? = artifactRepository.getById(id)
}
