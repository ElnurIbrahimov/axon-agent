package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.MemoryInsights
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.buildEpisodePrompt
import me.rerere.rikkahub.data.ai.memory.dayTranscript
import me.rerere.rikkahub.data.ai.memory.journalIncludes
import me.rerere.rikkahub.data.ai.memory.dueJournalEntries
import me.rerere.rikkahub.data.ai.memory.parseEpisode
import me.rerere.rikkahub.data.commitments.CommitmentDraft
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.forge.SkillEvaluator
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.utils.NotificationUtil
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "MemoryDream"

/** Phase 4 - deep-link extra: open the Journal page. */
internal const val EXTRA_OPEN_JOURNAL = "openJournal"

/**
 * Phase 4 - the nightly "dreaming" pass over memory, run once a day around 03:30:
 *  1. writes yesterday's page (summary, decisions, open loops, recurring themes) from the chats;
 *  2. turns the page's open loops into commitments (when commitment tracking is on);
 *  3. sums up what 3+ memories say about one person, place or project (D4, its own switch);
 *  4. lets old, unused memories fade to the archive and brings used ones back;
 *  5. tells the owner when journal calls have come due for checking.
 * Steps 1-3 follow the automatic-memory toggle; a manual run ignores it (explicit intent).
 */
class MemoryDreamWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val settingsStore: SettingsStore by inject()
    private val providerManager: ProviderManager by inject()
    private val conversationRepository: ConversationRepository by inject()
    private val memoryRepository: MemoryRepository by inject()
    private val commitmentStore: CommitmentStore by inject()
    private val journal: JournalStore by inject()
    private val scheduledJobRuns: me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao by inject()
    private val telegramChats: me.rerere.rikkahub.data.db.dao.TelegramChatDao by inject()
    private val telegramPrefs: me.rerere.rikkahub.data.telegram.TelegramBotPreferences by inject()
    private val beliefDao: me.rerere.rikkahub.data.db.dao.BeliefDao by inject()
    private val memoryDao: me.rerere.rikkahub.data.db.dao.MemoryDAO by inject()
    private val commitmentDao: me.rerere.rikkahub.data.db.dao.CommitmentDao by inject()
    private val forecastDao: me.rerere.rikkahub.data.db.dao.ForecastDao by inject()
    private val phoneLogDao: me.rerere.rikkahub.data.db.dao.PhoneLogDao by inject()
    private val behaviorDao: me.rerere.rikkahub.data.db.dao.BehaviorDao by inject()
    private val sayDoMiner: me.rerere.rikkahub.data.ai.memory.saydo.SayDoMiner by inject()
    private val behaviorBeliefs: me.rerere.rikkahub.data.ai.memory.saydo.BehaviorBeliefs by inject()
    private val failureModes: me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes by inject()
    private val habitPromotion: me.rerere.rikkahub.data.ai.memory.selfmodel.HabitPromotion by inject()
    private val selfModelBuilder: me.rerere.rikkahub.data.ai.memory.selfmodel.SelfModelBuilder by inject()
    private val phoneRecords by lazy { me.rerere.rikkahub.data.phone.PhoneRecords(applicationContext) }

    /** Tonight's replay order (the replay step), which tonight's re-tests follow. */
    private var replayTop: List<me.rerere.rikkahub.data.ai.memory.surprise.ReplayItem> = emptyList()

    /** The owner's own recent chats, read once a run for the chat_topic re-tests. */
    private var ownChats: List<me.rerere.rikkahub.data.model.Conversation>? = null

    private suspend fun ownChatsForProbes(): List<me.rerere.rikkahub.data.model.Conversation> =
        ownChats ?: conversationRepository.getRecentConversationsAll(OWN_CHATS_FOR_PROBES, ownOnly = true)
            // Z1-A minor: a chat bound to someone else's Telegram chat is left out by its binding, not its title.
            .filterNot { me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(it.id) }
            .also { ownChats = it }

    /** The belief ledger, or null (logged) when the repository has none. */
    private fun beliefLedger(): me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger? =
        memoryRepository.beliefs.also { if (it == null) Log.w(TAG, "no belief ledger; belief steps skipped") }

    /** Plan 2.3 - every probe the forecasts may use: his chats, commitments, phone records and day logs. */
    private fun surpriseProbes(): Map<String, me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbe> =
        me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbes.all(
            commitments = commitmentDao,
            phoneLog = phoneLogDao,
            phone = phoneRecords,
            ownChats = { ownChatsForProbes() },
            placeVisits = { day -> me.rerere.rikkahub.data.phone.PlaceVisits.visitsOn(applicationContext, phoneLogDao, day) },
        )

    override suspend fun doWork(): Result {
        bootRestoreGate.await()
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val settings = settingsStore.settingsFlowRaw.first()
        if (!manual && automationsPaused(settings)) return Result.success()
        val today = LocalDate.now()
        var pages: List<PageOutcome> = emptyList()
        // Each step on its own: a failed page (model error, an unreadable chat) used to skip the
        // decay and the due reminders for the night as well.
        val failed = runNightlySteps(
            listOf(
                "page" to {
                    if (manual || settings.memoryExtractionEnabled) {
                        pages = writeMissingPages(today, settings)
                    }
                },
                "insights" to {
                    if ((manual || settings.memoryExtractionEnabled) && settings.memoryInsightsEnabled) {
                        Log.i(TAG, "insights: ${writeInsights(settings)} written")
                    }
                },
                // M2 - what was saved today may make an older memory untrue; those are marked, never deleted.
                "staleness" to {
                    if (manual || settings.memoryExtractionEnabled) {
                        Log.i(TAG, "staleness: ${markStaleRows(settings)} marked possibly outdated")
                    }
                },
                // Plan 2.1-2.3 - the day logs, say-do and the Surprise Loop, before the belief steps
                // so tonight's replay order reaches tonight's re-tests. Coverage and usage are for
                // yesterday; forecasts are scored before tonight's are made.
                *surpriseNightSteps(
                    paused = automationsPaused(settings),
                    surpriseLoop = settings.memorySurpriseLoop,
                    usageSummary = settings.memoryUsageSummary,
                    sayDo = settings.memorySayDo,
                    coverage = {
                        val yesterday = today.minusDays(1)
                        val channels = me.rerere.rikkahub.data.ai.memory.surprise.CoverageCompiler.compile(applicationContext, phoneLogDao, yesterday)
                        val pruned = me.rerere.rikkahub.data.phone.PhoneLogRetention.prune(phoneLogDao, today)
                        Log.i(TAG, "coverage for $yesterday: $channels; $pruned old log rows pruned")
                    },
                    usage = {
                        val apps = me.rerere.rikkahub.data.phone.UsageSummary.summarize(applicationContext, phoneLogDao, today.minusDays(1))
                        Log.i(TAG, "usage summary: $apps apps")
                    },
                    saydo = { Log.i(TAG, "say-do: ${sayDoMiner.mine(System.currentTimeMillis())} events") },
                    behavior = { Log.i(TAG, "behaviour beliefs: ${behaviorBeliefs.update(System.currentTimeMillis())}") },
                    score = {
                        val ledger = beliefLedger()
                        if (ledger != null) {
                            val closed = me.rerere.rikkahub.data.ai.memory.surprise.ForecastScorer(
                                forecastDao = forecastDao,
                                ledger = ledger,
                                beliefDao = beliefDao,
                                memoryDao = memoryDao,
                                probes = surpriseProbes(),
                                ask = SkillEvaluator.judgeWith(settingsStore, providerManager, source = "miss_digest"),
                            ).scoreOpen(System.currentTimeMillis())
                            Log.i(TAG, "forecasts scored: $closed")
                        }
                        val cutoff = System.currentTimeMillis() - me.rerere.rikkahub.data.ai.memory.surprise.ForecastScorer.KEEP_SCORED_MS
                        Log.i(TAG, "forecasts pruned: ${forecastDao.pruneBefore(cutoff)} scored ones older than 180 days")
                    },
                    forecast = {
                        val made = me.rerere.rikkahub.data.ai.memory.surprise.Forecasts(
                            forecastDao = forecastDao,
                            phoneLogDao = phoneLogDao,
                            beliefDao = beliefDao,
                            memoryDao = memoryDao,
                            commitmentDao = commitmentDao,
                            journal = journal,
                            phone = phoneRecords,
                            probes = surpriseProbes(),
                            ask = SkillEvaluator.judgeWith(settingsStore, providerManager, source = "forecast"),
                        ).generate(System.currentTimeMillis())
                        Log.i(TAG, "forecasts made: $made")
                    },
                    replay = {
                        replayTop = me.rerere.rikkahub.data.ai.memory.surprise.ReplayPriority(
                            beliefDao = beliefDao,
                            memoryDao = memoryDao,
                            forecastDao = forecastDao,
                            behaviorDao = behaviorDao,
                            commitmentDao = commitmentDao,
                            phone = phoneRecords,
                        ).top(System.currentTimeMillis())
                        Log.i(TAG, "replay: ${replayTop.size} memories go first in tonight's re-tests")
                    },
                ).toTypedArray(),
                // Plan 4.1 - Axon's known failure modes with him, after tonight's say-do events and
                // forecast scores: at most one fast-model call, none when the patterns are unchanged.
                "lessons" to {
                    if ((manual || settings.memoryExtractionEnabled) && settings.memorySelfModel) {
                        Log.i(TAG, "lessons: ${failureModes.refresh(System.currentTimeMillis()).size} known failure modes")
                    }
                },
                // Plan 1.4/1.6 - beliefs: defaults for new rows, hypercorrection probes, spaced
                // re-tests, then tests for beliefs that have none. Each step on its own.
                *beliefNightSteps(
                    enabled = manual || settings.memoryExtractionEnabled,
                    backfill = {
                        val rows = me.rerere.rikkahub.data.ai.memory.belief.BeliefBackfill.run(beliefDao, memoryDao, System.currentTimeMillis())
                        Log.i(TAG, "belief backfill: $rows rows")
                    },
                    hypercorrection = {
                        val ledger = beliefLedger()
                        if (ledger != null) {
                            val night = me.rerere.rikkahub.data.ai.memory.belief.HypercorrectionProbe(memoryRepository, ledger, beliefDao, memoryDao)
                                .run(System.currentTimeMillis())
                            Log.i(TAG, "hypercorrection: $night")
                        }
                    },
                    retest = {
                        val ledger = beliefLedger()
                        if (ledger != null) {
                            val probes = me.rerere.rikkahub.data.ai.memory.probes.EvidenceProbes.standard(
                                context = applicationContext,
                                commitments = commitmentDao,
                                ownerMessages = { window ->
                                    me.rerere.rikkahub.data.ai.memory.probes.ownerMessagesIn(ownChatsForProbes(), window)
                                },
                            )
                            val night = me.rerere.rikkahub.data.ai.memory.belief.SpacedRetestRunner(ledger, beliefDao, probes)
                                .run(System.currentTimeMillis(), need = me.rerere.rikkahub.data.ai.memory.surprise.ReplayPriority.retestNeed(replayTop))
                            Log.i(TAG, "re-tests: $night")
                        }
                    },
                    makeTestable = {
                        val ledger = beliefLedger()
                        if (ledger != null) {
                            val night = me.rerere.rikkahub.data.ai.memory.belief.MakeTestableRunner(ledger, beliefDao, memoryDao, commitmentDao)
                                .run(SkillEvaluator.judgeWith(settingsStore, providerManager), System.currentTimeMillis())
                            Log.i(TAG, "make testable: $night")
                        }
                    },
                ).toTypedArray(),
                // Plan 4.3 - a habit Axon is sure of, staged as a skill for him to approve on the
                // Forge page (never installed): at most one a night, one fast-model call.
                "habit_promotion" to {
                    if ((manual || settings.memoryExtractionEnabled) && settings.memorySelfModel) {
                        Log.i(TAG, "habit promotion: ${habitPromotion.propose(System.currentTimeMillis())} staged for review")
                    }
                },
                // Plan 4.2 - the self-model, after tonight's lessons and belief updates: put together by
                // code (no model call) for the shared pool and each assistant with its own memory, and
                // left byte-for-byte as it was when nothing it rests on changed (the prompt cache).
                "self_model" to {
                    if (settings.memorySelfModel) {
                        val scopes = me.rerere.rikkahub.data.ai.memory.selfmodel.SelfModelBuilder.scopesFor(settings.assistants)
                        val rebuilt = selfModelBuilder.rebuildAll(scopes, System.currentTimeMillis())
                        Log.i(TAG, "self-model: $rebuilt of ${scopes.size} rebuilt")
                    }
                },
                "decay" to {
                    val (archived, restored) = memoryRepository.decayPass()
                    Log.i(TAG, "decay: $archived archived, $restored back")
                },
                "reminders" to {
                    val due = dueJournalEntries(journal.allEntries(), today)
                    if (due.isNotEmpty()) postDueNotification(due.size, due.first().statement)
                },
            ),
        )
        return Result.success(workDataOf(KEY_RESULT to dreamResult(pages, "page" in failed).name))
    }

    private suspend fun writeMissingPages(today: LocalDate, settings: me.rerere.rikkahub.data.datastore.Settings): List<PageOutcome> {
        val written = journal.allEpisodes().map { it.date }.toSet()
        val dates = pageDatesToWrite(today, written)
        if (dates.isEmpty()) return emptyList()
        val conversations = conversationRepository.getRecentConversationsAll(40, ownOnly = true)
        val notTheOwners = notTheOwnersChats(conversations, sinceMs = System.currentTimeMillis() - JOURNAL_LOOKBACK_MS)
        val include = { c: me.rerere.rikkahub.data.model.Conversation -> journalIncludes(c, settings, notTheOwners) }
        return dates.map { date -> writePage(date, conversations, settings.commitmentExtractionEnabled, include) }
    }

    /**
     * D4 - tonight's summaries across the shared pool and every private one, at most
     * [MemoryInsights.MAX_PER_NIGHT] calls. Returns how many were written.
     */
    private suspend fun writeInsights(settings: me.rerere.rikkahub.data.datastore.Settings): Int {
        val pools = (
            listOf(MemoryRepository.GLOBAL_MEMORY_ID) +
                settings.assistants.filter { it.enableMemory && !it.useGlobalMemory }.map { it.id.toString() }
            ).distinct()
        val jobs = pools
            .flatMap { pool -> MemoryInsights.jobs(memoryRepository.insightGroups(pool)).map { pool to it } }
            .sortedByDescending { it.second.sources.size }
            .take(MemoryInsights.MAX_PER_NIGHT)
        val ask = SkillEvaluator.judgeWith(settingsStore, providerManager)
        var written = 0
        for ((pool, job) in jobs) {
            val text = ask(MemoryInsights.prompt(job.name, job.sources.map { it.content }))
                ?.let(MemoryInsights::parse) ?: continue
            memoryRepository.saveInsight(pool, job.name, job.insightId, MemoryInsights.content(job.name, text))
            written++
        }
        return written
    }

    /** Chats a scheduled job ran in, and the Telegram bot's chats: not the owner's own words. */
    /** M2 - the staleness pass over the shared pool and every private one. Returns how many rows it marked. */
    private suspend fun markStaleRows(settings: me.rerere.rikkahub.data.datastore.Settings): Int {
        val pools = (
            listOf(MemoryRepository.GLOBAL_MEMORY_ID) +
                settings.assistants.filter { it.enableMemory && !it.useGlobalMemory }.map { it.id.toString() }
            ).distinct()
        val ask = SkillEvaluator.judgeWith(settingsStore, providerManager)
        val now = System.currentTimeMillis()
        return pools.sumOf { pool ->
            val rows = memoryRepository.getMemoriesOfAssistant(pool)
            me.rerere.rikkahub.data.ai.memory.MemoryStaleness.run(
                rows = rows,
                nowMs = now,
                related = { row ->
                    me.rerere.rikkahub.data.ai.memory.MemoryStaleness.relatedRows(
                        memoryRepository.extractionCandidates(pool, row.content, me.rerere.rikkahub.data.ai.memory.MemoryStaleness.RELATED),
                        rows,
                    )
                },
                ask = ask,
                mark = { id -> memoryRepository.setSuspectStale(id, true) },
            )
        }
    }

    private suspend fun notTheOwnersChats(
        conversations: List<me.rerere.rikkahub.data.model.Conversation>,
        sinceMs: Long,
    ): Set<String> {
        val cron = runCatching { scheduledJobRuns.recentAll(JOB_RUN_SCAN) }
            .onFailure { Log.w(TAG, "scheduled-job runs unreadable; their chats stay out", it) }
            .getOrDefault(emptyList())
            .filter { it.startedAtMs >= sinceMs }
            .mapNotNull { it.conversationId }
        // The owner's own direct chat with the bot (a private chat with a whitelisted user)
        // is the owner's words; groups and other senders are not.
        // The owner is the bot's default chat, or the one whitelisted person when there is only
        // one: a second whitelisted person's chat is not the owner's words.
        val cfg = runCatching { telegramPrefs.current() }
            .onFailure { Log.w(TAG, "telegram settings unreadable; all telegram chats stay out", it) }
            .getOrNull()
        // The same test lets that chat feed post-turn extraction (TelegramBotService).
        val telegram = othersTelegramConversations(conversations, telegramChats, cfg?.ownerChatId())
        return (cron + telegram).toSet()
    }

    private suspend fun writePage(
        date: String,
        conversations: List<me.rerere.rikkahub.data.model.Conversation>,
        openLoopsToCommitments: Boolean,
        include: (me.rerere.rikkahub.data.model.Conversation) -> Boolean,
    ): PageOutcome {
        val episodes = journal.allEpisodes()
        val transcript = dayTranscript(conversations, date, include = include)
        if (transcript.text.isBlank()) return PageOutcome.EMPTY
        val prompt = buildEpisodePrompt(date, transcript.text, episodes.filter { it.date < date })
        val answer = SkillEvaluator.judgeWith(settingsStore, providerManager)(prompt) ?: return PageOutcome.NO_ANSWER
        val episode = parseEpisode(answer, date, transcript.conversationIds) ?: return PageOutcome.UNREADABLE
        journal.saveEpisode(episode)
        rememberFromPage(episode, episodes.filter { it.date < date })
        ideasFromPage(answer, date)
        if (openLoopsToCommitments && episode.openLoops.isNotEmpty()) {
            val added = commitmentStore.addDrafts(
                episode.openLoops.map { CommitmentDraft(it) },
                sourceConversationId = null,
                skipClosedSinceMs = System.currentTimeMillis() - CommitmentStore.NIGHTLY_REOPEN_QUIET_MS,
                looseMatch = true,
            )
            Log.i(TAG, "page for $date: ${episode.openLoops.size} open loops, $added new commitments")
        }
        return PageOutcome.WRITTEN
    }

    /**
     * Memory plan 3.4 - the ideas the page found (same call) become his ideas, origin "journal";
     * one his chat already noted is skipped. A failure is logged; the page stands.
     */
    private suspend fun ideasFromPage(answer: String, date: String) {
        val found = me.rerere.rikkahub.data.ai.memory.ideas.parsePageIdeas(answer)
        if (found.isEmpty()) return
        val ideas = memoryRepository.ideas ?: return
        try {
            Log.i(TAG, "page for $date: ${ideas.recordFromPage(found, date)} of ${found.size} ideas new")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "page ideas not saved for $date", e)
        }
    }

    /**
     * The day's decisions and its recurring themes go into memory (merged with any that say the
     * same), tagged by kind, so the agent knows them without reading the journal.
     */
    private suspend fun rememberFromPage(
        episode: me.rerere.rikkahub.data.ai.memory.DayEpisode,
        before: List<me.rerere.rikkahub.data.ai.memory.DayEpisode>,
    ) {
        val items = me.rerere.rikkahub.data.ai.memory.journalMemories(episode, before)
        if (items.isEmpty()) return
        // The journal reads only chats of assistants on the shared pool (journalIncludes), so what
        // it learns goes there. It used to follow whichever assistant was current at 03:30, and
        // with a private one selected the facts landed where no shared-pool assistant sees them.
        val pool = MemoryRepository.GLOBAL_MEMORY_ID
        items.forEach { item ->
            runCatching {
                // A model's summary of his day, not his words: it starts as inferred, not "he said it, sure".
                val row = memoryRepository.reconcileExtracted(pool, item.text, provenance = Provenance(BeliefSource.INFERRED))
                // Merged into a row that already has a kind (a person, a preference): leave it.
                if (me.rerere.rikkahub.data.ai.memory.memoryKindOf(row.tags) == null) {
                    val tags = row.tags?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty() +
                        (me.rerere.rikkahub.data.ai.memory.KIND_TAG_PREFIX + item.kind)
                    memoryRepository.setTags(row.id, tags.distinct())
                }
            }.onFailure { Log.w(TAG, "journal memory not saved: ${item.kind}", it) }
        }
        Log.i(TAG, "page for ${episode.date}: ${items.size} memories from the journal")
    }

    private fun postDueNotification(count: Int, first: String) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, ctx.getString(R.string.journal_title), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val intent = Intent(ctx, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_JOURNAL, true)
        }
        val pending = PendingIntent.getActivity(ctx, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        NotificationUtil.notify(ctx, CHANNEL_ID, NOTIFICATION_ID) {
            title = ctx.resources.getQuantityString(R.plurals.journal_due_notification_title, count, count)
            content = first
            category = NotificationCompat.CATEGORY_REMINDER
            autoCancel = true
            contentIntent = pending
        }
    }

    companion object {
        private const val WORK_NAME = "memory_dream_daily"
        internal const val WORK_NAME_MANUAL = "memory_dream_manual"
        internal const val KEY_MANUAL = "manual"
        /** What a run did with the pages, a [DreamResult] name. */
        internal const val KEY_RESULT = "result"
        private const val CHANNEL_ID = "memory_journal"
        // Its own id (NotificationIds): it once shared 742_002 with the safe-backup warning.
        internal const val NOTIFICATION_ID = me.rerere.rikkahub.utils.NotificationIds.MEMORY_DREAM

        /** How far back the pages written in one run reach (up to 3 missed days plus today). */
        private const val JOURNAL_LOOKBACK_MS = 5L * 24 * 60 * 60 * 1000

        /** Recent scheduled-job runs scanned for the chats they ran in. */
        private const val JOB_RUN_SCAN = 500

        /** The owner's most recent chats the chat_topic re-tests read. */
        private const val OWN_CHATS_FOR_PROBES = 60

        /** Minutes from [now] to the next 03:30. */
        internal fun minutesUntilNight(now: LocalDateTime): Long {
            val tonight = now.toLocalDate().atTime(LocalTime.of(3, 30))
            val next = if (now.isBefore(tonight)) tonight else tonight.plusDays(1)
            return Duration.between(now, next).toMinutes()
        }

        /**
         * Daily registration; safe on every app start. The page needs the model, so the pass waits
         * for a network. UPDATE (not KEEP) so an existing registration picks that constraint up.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<MemoryDreamWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(minutesUntilNight(LocalDateTime.now()), TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            // KEEP: called at every launch; the night-time slot never changes, so an armed pass is
            // left exactly as it is instead of being rewritten each time.
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** "Write yesterday's page now" from the Journal page. */
        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<MemoryDreamWorker>()
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/** What writing one day's page came to. */
internal enum class PageOutcome { WRITTEN, EMPTY, NO_ANSWER, UNREADABLE }

/** What "Write yesterday's page now" reports. */
enum class DreamResult { WRITTEN, ALREADY, EMPTY, NO_MODEL, FAILED }

/** One result for the pages a run tried; the button used to grey out and say nothing. */
internal fun dreamResult(pages: List<PageOutcome>, pageStepFailed: Boolean): DreamResult = when {
    pageStepFailed -> DreamResult.FAILED
    pages.isEmpty() -> DreamResult.ALREADY
    PageOutcome.WRITTEN in pages -> DreamResult.WRITTEN
    pages.all { it == PageOutcome.EMPTY } -> DreamResult.EMPTY
    PageOutcome.NO_ANSWER in pages -> DreamResult.NO_MODEL
    else -> DreamResult.FAILED
}

/**
 * Runs each nightly step in order, each on its own: [steps] is (name, step). A failure is logged
 * and the next step still runs; cancellation stops the whole pass. Returns the names that failed.
 */
internal suspend fun runNightlySteps(steps: List<Pair<String, suspend () -> Unit>>): List<String> {
    val failed = mutableListOf<String>()
    for ((name, step) in steps) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MemoryDreamWorker", "nightly step '$name' failed", e)
            failed += name
        }
    }
    return failed
}

/** Plan 1.4/1.6 - the belief steps, in the order the night runs them. */
internal val BELIEF_NIGHT_STEPS = listOf("belief_backfill", "hypercorrection", "retest", "make_testable")

/**
 * The night's belief steps for [runNightlySteps], each its own step (one failing never stops the
 * next) and each following the automatic-memory toggle ([enabled]) like the page and staleness
 * steps: backfill first (new memories get a belief), then the hypercorrection probes, the spaced
 * re-tests, and last the call that gives untested beliefs a test.
 */
internal fun beliefNightSteps(
    enabled: Boolean,
    backfill: suspend () -> Unit,
    hypercorrection: suspend () -> Unit,
    retest: suspend () -> Unit,
    makeTestable: suspend () -> Unit,
): List<Pair<String, suspend () -> Unit>> {
    val bodies = listOf(backfill, hypercorrection, retest, makeTestable)
    return BELIEF_NIGHT_STEPS.zip(bodies) { name, body ->
        val step: suspend () -> Unit = { if (enabled) body() }
        name to step
    }
}

/** Plan 2.1-2.3 - the day-log, say-do and Surprise Loop steps, in the order the night runs them. */
internal val SURPRISE_NIGHT_STEPS = listOf("coverage", "usage", "saydo", "behavior", "score", "forecast", "replay")

/**
 * The night's day-log, say-do and Surprise Loop steps for [runNightlySteps], each its own step (one
 * failing never stops the next): what the logs saw yesterday and the usage summary, then say-do
 * mining and the habits it supports, then scoring the forecasts whose day is over before tonight's
 * are made, and replay last. Nothing runs while automations are [paused]; each also follows its
 * switch: usage [usageSummary], say-do and habits [sayDo], score / forecast / replay [surpriseLoop].
 */
internal fun surpriseNightSteps(
    paused: Boolean,
    surpriseLoop: Boolean,
    usageSummary: Boolean,
    sayDo: Boolean,
    coverage: suspend () -> Unit,
    usage: suspend () -> Unit,
    saydo: suspend () -> Unit,
    behavior: suspend () -> Unit,
    score: suspend () -> Unit,
    forecast: suspend () -> Unit,
    replay: suspend () -> Unit,
): List<Pair<String, suspend () -> Unit>> {
    val switches = listOf(true, usageSummary, sayDo, sayDo, surpriseLoop, surpriseLoop, surpriseLoop)
    val bodies = listOf(coverage, usage, saydo, behavior, score, forecast, replay)
    return SURPRISE_NIGHT_STEPS.indices.map { index ->
        val on = !paused && switches[index]
        val body = bodies[index]
        val step: suspend () -> Unit = { if (on) body() }
        SURPRISE_NIGHT_STEPS[index] to step
    }
}

/**
 * The days the nightly pass writes a journal page for, oldest first: the last [maxBack] days
 * that have none. The pass used to look only at its own yesterday, so a night spent offline (or
 * with the model down) lost that day's page for good.
 */
internal fun pageDatesToWrite(today: LocalDate, written: Set<String>, maxBack: Int = 3): List<String> =
    (maxBack downTo 1).map { today.minusDays(it.toLong()).toString() }.filter { it !in written }

/** The title the Telegram bridge gives a chat: "[Telegram <chat id>]". */
private val TELEGRAM_TITLE = Regex("""^\[Telegram (-?\d+)]""")

/**
 * Whether the journal leaves a chat out as someone else's words: any Telegram chat bound to it is
 * not his own private chat with the bot ([ownerChatId]), as for isOthersTurn (a room bridged to
 * his chat and someone else's is theirs too), or, with no binding left (/new), the chat its
 * "[Telegram n]" title names is not.
 */
internal fun journalSkipsChat(boundChatIds: List<Long>, title: String, ownerChatId: Long?): Boolean {
    val chatIds = boundChatIds.ifEmpty { listOfNotNull(TELEGRAM_TITLE.find(title)?.groupValues?.get(1)?.toLongOrNull()) }
    return chatIds.any { it != ownerChatId }
}

/**
 * The ids of [conversations] the journal leaves out as someone else's words ([journalSkipsChat]),
 * read over every Telegram chat bound to each one. A failed lookup leaves the chat out.
 */
internal suspend fun othersTelegramConversations(
    conversations: List<me.rerere.rikkahub.data.model.Conversation>,
    telegramChats: me.rerere.rikkahub.data.db.dao.TelegramChatDao,
    ownerChatId: Long?,
): List<String> = conversations.filter { conversation ->
    val id = conversation.id.toString()
    runCatching {
        // A chat /new left behind has no mapping any more; its title still names the chat.
        journalSkipsChat(telegramChats.chatIdsForConversation(id), conversation.title, ownerChatId)
    }
        .onFailure { Log.w(TAG, "telegram chat lookup failed for $id", it) }
        .getOrDefault(true)
}.map { it.id.toString() }
