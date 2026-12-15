package me.rerere.rikkahub.ui.pages.today

import android.app.Application
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.memory.JournalEntry
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.dueJournalEntries
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.sync.RestoreTest
import me.rerere.rikkahub.data.sync.SafeBackupPassphraseStore
import me.rerere.rikkahub.data.sync.safeBackupPassphraseCheckDue
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.TimelineRepository
import me.rerere.rikkahub.data.ai.memory.WeeklyMemoryReview
import me.rerere.rikkahub.data.ai.memory.weeklyReviewPicks
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.pages.memoryreview.memoryReviewScope
import java.time.LocalDate
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import java.time.ZoneId

/** What the Today page says about backups. */
internal data class TodayBackup(
    val safeBackupOn: Boolean,
    val safeBackupLastMs: Long,
    val safeBackupError: String,
    val snapshotOn: Boolean,
    val snapshotLastMs: Long,
    val restoreTest: RestoreTest.Outcome?,
    /** When a copy last left the phone; 0 when none has. */
    val offPhoneLastMs: Long = 0L,
    /** When sending one off the phone was first tried; 0 before the first try. */
    val offPhoneSinceMs: Long = 0L,
)

/**
 * The Today page: what is due, what runs now, what happened today, and whether the backups
 * are fresh. Read-only apart from ticking a commitment done.
 */
class TodayVM(
    private val app: Application,
    private val commitments: CommitmentStore,
    private val journal: JournalStore,
    runs: AgentRunRepository,
    private val timelineRepository: TimelineRepository,
    private val settingsStore: SettingsStore,
    private val memories: MemoryRepository,
    conversations: me.rerere.rikkahub.data.repository.ConversationRepository,
    chatService: me.rerere.rikkahub.service.ChatService,
    beliefDao: me.rerere.rikkahub.data.db.dao.BeliefDao,
    sayDoQuestions: me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestions,
    lastNight: me.rerere.rikkahub.data.ai.memory.surprise.LastNight,
    ideaMemory: me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory,
    ideaRevival: me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevival,
    // T4 - the brief's city (its job's prompt) and the client the weather line is read with.
    private val jobs: me.rerere.rikkahub.data.repository.ScheduledJobRepository,
    private val okHttpClient: okhttp3.OkHttpClient,
    private val safeBackupPassphrase: SafeBackupPassphraseStore,
) : ViewModel() {

    private val _passphraseCheckDue = MutableStateFlow(false)
    /** The monthly "type your backup passphrase once" check is due ([safeBackupPassphraseCheckDue]). */
    val passphraseCheckDue: StateFlow<Boolean> = _passphraseCheckDue.asStateFlow()

    private val _agenda = MutableStateFlow<List<AgendaEvent>?>(null)
    /** T4 - today's calendar events; null without the calendar permission (no card). */
    internal val agenda: StateFlow<List<AgendaEvent>?> = _agenda.asStateFlow()

    private val _weather = MutableStateFlow<String?>(null)
    /** T4 - the brief's weather line, when the daily brief has a city. */
    val weather: StateFlow<String?> = _weather.asStateFlow()

    /** Memory plan Batch 2 - Check this, Which is true?, Last night: each at most once a day. */
    private val memoryCards = TodayMemoryCards(app, AppMemoryCardSource(memories, beliefDao, sayDoQuestions, lastNight))

    private val _cards = MutableStateFlow(MemoryCards())

    /** Today's memory cards and the weekly "How well Axon knows you" link. */
    internal val cards: StateFlow<MemoryCards> = _cards.asStateFlow()

    /** Memory plan Batch 3 - "A new paper may revive an idea": at most once a day. */
    private val ideaCard = TodayIdeaCard(app, AppIdeaCardSource(ideaRevival, ideaMemory))

    private val _idea = MutableStateFlow<me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevivalCard?>(null)

    /** Today's idea-revival card; null = none waits, it was answered today, or it is turned off. */
    internal val idea: StateFlow<me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevivalCard?> = _idea.asStateFlow()

    /** U1 - what waits on the owner comes first on Today. */
    val waiting = chatService.waitingOnOwner

    /** Rooms with minutes from today, newest first. */
    val rooms: StateFlow<List<TodayRoom>> = conversations.observeRoomConfigs()
        .distinctUntilChanged()
        .map { rows -> todayRooms(rows, LocalDate.now().toString()) }
        .flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val due: StateFlow<List<CommitmentEntity>?> = commitments.allFlow
        .map<List<CommitmentEntity>, List<CommitmentEntity>?> { dueToday(it, endOfToday()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** T3 - the oldest open loops with no date ("Still open"), so they don't sink. */
    val stillOpen: StateFlow<List<CommitmentEntity>> = commitments.allFlow
        .map { stillOpen(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val calls: StateFlow<List<JournalEntry>> = journal.entries
        .map { entries -> entries?.let { dueJournalEntries(it, LocalDate.now()) }.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val running: StateFlow<List<AgentRun>> = runs.observeInFlight()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _reviewDue = MutableStateFlow(false)
    /** True when this week's memory check is due and there is something to check. */
    val reviewDue: StateFlow<Boolean> = _reviewDue.asStateFlow()

    private val _yesterday = MutableStateFlow<YesterdayCard?>(null)
    /** M7c - yesterday's page: its summary and the loops it left open (minus the ones handled here). */
    val yesterday: StateFlow<YesterdayCard?> = _yesterday.asStateFlow()

    private val _askFewer = MutableStateFlow<Set<String>>(emptySet())
    /** M5 - sources shown on five days with no answer: Today asks "Fewer of these?". */
    val askFewer: StateFlow<Set<String>> = _askFewer.asStateFlow()

    private val _followUps = MutableStateFlow<List<me.rerere.rikkahub.data.model.AssistantMemory>>(emptyList())
    /** M7b - past events worth one "how did it go?". */
    val followUps: StateFlow<List<me.rerere.rikkahub.data.model.AssistantMemory>> = _followUps.asStateFlow()

    private val _events = MutableStateFlow<List<TimelineEvent>?>(null)
    val events: StateFlow<List<TimelineEvent>?> = _events.asStateFlow()

    internal val backup: StateFlow<TodayBackup?> = settingsStore.settingsFlow
        .map {
            // The placeholder served before the store is read (or while it can't be) is not his
            // settings: read as his, it would say "backup is off" at the top of Today.
            if (it.init) {
                null
            } else {
                TodayBackup(
                    safeBackupOn = it.safeBackupEnabled,
                    safeBackupLastMs = it.safeBackupLastSuccessAt,
                    safeBackupError = it.safeBackupLastError,
                    snapshotOn = it.autoSnapshotEnabled,
                    snapshotLastMs = it.autoSnapshotLastRunAt,
                    restoreTest = RestoreTest.last(app),
                    offPhoneLastMs = it.safeBackupOffPhoneAt,
                    offPhoneSinceMs = it.safeBackupOffPhoneSince,
                )
            }
        }
        // The restore test's result is read from preferences on disk.
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch { journal.load() }
        // Elapsed snoozes count as due again, as on the Commitments page.
        viewModelScope.launch { commitments.reopenDueSnoozes() }
    }

    /** Reloads today's events and the review state; the page calls it on every resume, the first included. */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            // T4 - his calendar for today (local, no model call), then the brief's weather line.
            _agenda.value = todayAgenda(app)
            val brief = runCatching { jobs.getById(me.rerere.rikkahub.data.brief.DailyBriefJob.JOB_ID) }
                .onFailure { Log.w(TAG, "today: brief job read failed", it) }
                .getOrNull()
            _weather.value = brief?.takeIf { it.enabled }?.let { briefCity(it.prompt) }?.let { TodayWeather.line(okHttpClient, it) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            _reviewDue.value = WeeklyMemoryReview.isDue(app) && runCatching {
                val pool = memoryReviewScope(loadedSettings(settingsStore.settingsFlow))
                // The same inputs as the review page: a week whose only open cards were conflicts or
                // duplicates used to read as nothing to review here.
                val conflicts = runCatching { memories.findSuspectedConflicts(pool) }
                    .onFailure { Log.w(TAG, "today: conflict scan failed", it) }
                    .getOrNull().orEmpty()
                    .flatMap { listOf(it.older.id, it.newer.id) }
                    .toSet()
                val duplicates = runCatching { memories.suggestDuplicates(pool) }
                    .onFailure { Log.w(TAG, "today: duplicate scan failed", it) }
                    .getOrNull().orEmpty()
                val pins = runCatching { memories.pinSuggestions(pool) }
                    .onFailure { Log.w(TAG, "today: pin suggestions unreadable", it) }
                    .getOrDefault(emptySet())
                weeklyReviewPicks(memories.getMemoriesOfAssistant(pool), conflicts, System.currentTimeMillis(), duplicates, pinSuggestions = pins).isNotEmpty()
            }.onFailure { Log.w(TAG, "memory review check failed", it) }.getOrDefault(false)
        }
        viewModelScope.launch(Dispatchers.IO) {
            _yesterday.value = if (ProactiveFeedback.isMuted(app, ProactiveFeedback.YESTERDAY)) null else runCatching {
                yesterdayCard(journal.allEpisodes(), LocalDate.now(), handledLoops(app))
            }.onFailure { Log.w(TAG, "today: yesterday's page failed", it) }.getOrNull()
            if (_yesterday.value?.openLoops?.isNotEmpty() == true) noteShown(ProactiveFeedback.YESTERDAY)
        }
        viewModelScope.launch(Dispatchers.IO) {
            _followUps.value = if (ProactiveFeedback.isMuted(app, ProactiveFeedback.FOLLOW_UPS)) emptyList() else runCatching {
                val pool = memoryReviewScope(loadedSettings(settingsStore.settingsFlow))
                me.rerere.rikkahub.data.ai.memory.eventsToFollowUp(memories.getMemoriesOfAssistant(pool), LocalDate.now())
            }.onFailure { Log.w(TAG, "today: event follow-ups failed", it) }.getOrDefault(emptyList())
            if (_followUps.value.isNotEmpty()) noteShown(ProactiveFeedback.FOLLOW_UPS)
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { timelineRepository.recent() }
                .onSuccess { _events.value = todayEvents(it, startOfToday()) }
                .onFailure {
                    Log.w(TAG, "today's timeline failed", it)
                    _events.value = emptyList()
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val settings = loadedSettings(settingsStore.settingsFlow)
            val loaded = memoryCards.load(sayDoOn = settings.memorySayDo, surpriseLoopOn = settings.memorySurpriseLoop)
            _cards.value = loaded
            _askFewer.update { it - TodayMemoryCards.SOURCES + loaded.askFewer }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = ideaCard.load()
            _idea.value = loaded.card
            _askFewer.update { if (loaded.askFewer) it + TodayIdeaCard.SOURCE else it - TodayIdeaCard.SOURCE }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val settings = loadedSettings(settingsStore.settingsFlow)
            _passphraseCheckDue.value = safeBackupPassphraseCheckDue(
                enabled = settings.safeBackupEnabled,
                passphraseSet = safeBackupPassphrase.isSet(),
                lastTypedAt = safeBackupPassphrase.lastTypedCorrectlyAt(),
                now = System.currentTimeMillis(),
            )
        }
    }

    /**
     * His answer to the passphrase check: true (right) records it and hides the check for 30 days,
     * false (wrong) leaves it, null means the saved passphrase cannot be opened right now, which
     * is neither. [candidate] is wiped either way.
     */
    suspend fun checkSafeBackupPassphrase(candidate: CharArray): Boolean? = withContext(Dispatchers.IO) {
        try {
            safeBackupPassphrase.matches(candidate)
        } finally {
            candidate.fill('\u0000')
        }
    }.also { if (it == true) _passphraseCheckDue.value = false }

    /** "Revive" on the idea card: the idea is active again; gone for today. */
    fun reviveIdea() {
        val card = _idea.value ?: return
        _idea.value = null
        _askFewer.update { it - TodayIdeaCard.SOURCE }
        viewModelScope.launch(Dispatchers.IO) { ideaCard.revive(card) }
    }

    /** "Dismiss" on the idea card: gone for today (its hit was marked seen when shown). */
    fun dismissIdea() {
        if (_idea.value == null) return
        _idea.value = null
        _askFewer.update { it - TodayIdeaCard.SOURCE }
        ideaCard.dismiss()
    }

    /** "Open report" on the idea card: an answer; the card stays for Revive or Dismiss. */
    fun openedIdeaReport() {
        _askFewer.update { it - TodayIdeaCard.SOURCE }
        ideaCard.opened()
    }

    /** "True" / "Not true" / "Skip" on the Check this card. */
    fun answerCheck(card: me.rerere.rikkahub.data.ai.memory.belief.CheckCard, answer: me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer) {
        _cards.update { it.copy(check = null) }
        _askFewer.update { it - ProactiveFeedback.CHECK_THIS }
        viewModelScope.launch(Dispatchers.IO) { memoryCards.answerCheck(card, answer) }
    }

    /** His pick on the Which is true? card ("Depends…" also opens a chat, on the page). */
    fun answerSayDo(
        question: me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion,
        choice: me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice,
    ) {
        _cards.update { it.copy(sayDo = null) }
        _askFewer.update { it - ProactiveFeedback.SAY_DO }
        viewModelScope.launch(Dispatchers.IO) { memoryCards.answerSayDo(question, choice) }
    }

    /** "Got it" on the Last night card. */
    fun dismissLastNight() {
        val card = _cards.value.lastNight ?: return
        _cards.update { it.copy(lastNight = null) }
        _askFewer.update { it - ProactiveFeedback.LAST_NIGHT }
        viewModelScope.launch(Dispatchers.IO) { memoryCards.dismissLastNight(card) }
    }

    private fun noteShown(source: String) {
        ProactiveFeedback.shown(app, source, LocalDate.now().toString())
        val ask = ProactiveFeedback.shouldAsk(app, source)
        _askFewer.update { if (ask) it + source else it - source }
    }

    private fun noteAnswered(source: String) {
        ProactiveFeedback.answered(app, source)
        _askFewer.update { it - source }
    }

    /** M5 - the owner's answer to "Fewer of these?". */
    fun decideFewer(source: String, fewer: Boolean) {
        ProactiveFeedback.decide(app, source, fewer)
        _askFewer.update { it - source }
        if (fewer) {
            if (source == ProactiveFeedback.FOLLOW_UPS) _followUps.value = emptyList()
            if (source == ProactiveFeedback.YESTERDAY) _yesterday.value = null
            if (source == ProactiveFeedback.CHECK_THIS) _cards.update { it.copy(check = null) }
            if (source == ProactiveFeedback.SAY_DO) _cards.update { it.copy(sayDo = null) }
            if (source == ProactiveFeedback.LAST_NIGHT) _cards.update { it.copy(lastNight = null) }
            if (source == ProactiveFeedback.IDEA_REVIVAL) _idea.value = null
        }
    }

    /** M7c - an open loop from yesterday becomes a to-do on the commitments list. */
    fun loopToCommitment(text: String) {
        handleLoop(text)
        viewModelScope.launch { runCatching { commitments.add(text) }.onFailure { Log.w(TAG, "today: loop to commitment failed", it) } }
    }

    /** M7c - an open loop from yesterday the owner says is done or not worth keeping. */
    fun dismissLoop(text: String) = handleLoop(text)

    private fun handleLoop(text: String) {
        noteAnswered(ProactiveFeedback.YESTERDAY)
        val card = _yesterday.value ?: return
        markLoopHandled(app, card.date, text)
        _yesterday.value = card.copy(openLoops = card.openLoops - text).takeIf { it.summary.isNotBlank() || it.openLoops.isNotEmpty() }
    }

    /** M7b - asked (the owner is telling the chat) or not to be asked: either way, once. */
    fun followedUp(id: Int) {
        noteAnswered(ProactiveFeedback.FOLLOW_UPS)
        _followUps.value = _followUps.value.filterNot { it.id == id }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { memories.markAsked(id) }.onFailure { Log.w(TAG, "today: follow-up mark failed (#$id)", it) }
        }
    }

    fun markDone(id: String) {
        viewModelScope.launch { commitments.setStatus(id, CommitmentStatus.DONE) }
    }

    /** "Still open": back tomorrow morning (it then rings like a dated to-do). */
    fun snoozeTomorrow(id: String) {
        viewModelScope.launch { commitments.snooze(id, me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM.dueMs(daysFromNow = 1)) }
    }

    /** "Still open" → Set a date: due [daysFromNow] days from now at 09:00, with its own alarm. */
    fun setDate(id: String, daysFromNow: Long) {
        viewModelScope.launch { commitments.setDue(id, me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM.dueMs(daysFromNow)) }
    }

    companion object {
        private const val TAG = "TodayVM"
        const val MAX_EVENTS = 12

        private fun startOfToday(zone: ZoneId = ZoneId.systemDefault()): Long =
            LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()

        private fun endOfToday(zone: ZoneId = ZoneId.systemDefault()): Long =
            LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}

/** Open commitments due before [endOfDayMs] (today's and the overdue ones), soonest first. */
internal fun dueToday(all: List<CommitmentEntity>, endOfDayMs: Long): List<CommitmentEntity> =
    all.filter { it.status == CommitmentStatus.OPEN && it.dueAt != null && it.dueAt < endOfDayMs }
        .sortedBy { it.dueAt }

/** T3 - the [max] oldest open commitments with no date: the "Still open" card (none, no card). */
internal fun stillOpen(all: List<CommitmentEntity>, max: Int = 5): List<CommitmentEntity> =
    all.filter { it.status == CommitmentStatus.OPEN && it.dueAt == null }
        .sortedBy { it.createdAt }
        .take(max)

/** Today's events, newest first, capped. */
internal fun todayEvents(all: List<TimelineEvent>, startOfDayMs: Long, max: Int = TodayVM.MAX_EVENTS): List<TimelineEvent> =
    all.filter { it.timestampMs >= startOfDayMs }
        .sortedByDescending { it.timestampMs }
        .take(max)

/** A room on the Today page: its minutes from today. */
data class TodayRoom(val id: String, val title: String, val minutes: String, val atMs: Long)

internal fun todayRooms(rows: List<me.rerere.rikkahub.data.db.dao.RoomConfigRow>, today: String): List<TodayRoom> =
    rows.mapNotNull { row ->
        val config = me.rerere.rikkahub.room.RoomConfig.decode(row.roomConfig)
        // An aside (minutes written before asides stopped writing them) is part of its room.
        if (!me.rerere.rikkahub.room.RoomAside.writesMinutes(config)) return@mapNotNull null
        val minutes = config.minutes?.takeIf { it.day == today } ?: return@mapNotNull null
        TodayRoom(row.id, row.title, minutes.text, minutes.atMs)
    }.sortedByDescending { it.atMs }

/** M7c - yesterday's page as the Today card shows it. */
data class YesterdayCard(val date: String, val summary: String, val openLoops: List<String>)

/** Yesterday's page, its loops minus [handled] ("date|text"); null when there is no page for yesterday. */
internal fun yesterdayCard(
    episodes: List<me.rerere.rikkahub.data.ai.memory.DayEpisode>,
    today: LocalDate,
    handled: Set<String>,
): YesterdayCard? {
    val date = today.minusDays(1).toString()
    val page = episodes.firstOrNull { it.date == date } ?: return null
    val loops = page.openLoops.filter { "$date|$it" !in handled }.take(MAX_YESTERDAY_LOOPS)
    return YesterdayCard(date, page.summary.trim(), loops).takeIf { it.summary.isNotBlank() || it.openLoops.isNotEmpty() }
}

private const val MAX_YESTERDAY_LOOPS = 5
private const val TODAY_PREFS = "today_card"
private const val KEY_HANDLED_LOOPS = "handled_loops"

/** Loops handled on the card, as "date|text"; only the last two days are kept. */
internal fun handledLoops(context: android.content.Context): Set<String> =
    context.getSharedPreferences(TODAY_PREFS, android.content.Context.MODE_PRIVATE).getStringSet(KEY_HANDLED_LOOPS, emptySet()).orEmpty()

private fun markLoopHandled(context: android.content.Context, date: String, text: String) {
    val prefs = context.getSharedPreferences(TODAY_PREFS, android.content.Context.MODE_PRIVATE)
    val keep = LocalDate.now().minusDays(2).toString()
    val next = prefs.getStringSet(KEY_HANDLED_LOOPS, emptySet()).orEmpty()
        .filter { it.substringBefore('|') >= keep }
        .toSet() + "$date|$text"
    prefs.edit { putStringSet(KEY_HANDLED_LOOPS, next) }
}
