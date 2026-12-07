package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomDaily
import kotlinx.coroutines.flow.first
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

private const val TAG = "RoomStandup"

/**
 * The rooms' morning standup: once an hour it looks for rooms whose standup time has come
 * today, and in each one every agent posts a short update for the owner (the app's hidden
 * standup message starts the round). The minutes then put it on the Today page. The check is
 * armed only while some room has a standup set: the app start cancels it when none has, and
 * switching one on in a room arms it at once.
 */
class RoomStandupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val conversations: ConversationRepository by inject()
    private val chatService: ChatService by inject()
    private val commitmentStore: me.rerere.rikkahub.data.commitments.CommitmentStore by inject()
    private val journalStore: me.rerere.rikkahub.data.ai.memory.JournalStore by inject()
    private val jobRunDao: me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao by inject()
    private val jobs: me.rerere.rikkahub.data.repository.ScheduledJobRepository by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        if (automationsPaused(getKoin().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlowRaw.first())) return Result.success()
        return try {
            val at = now()
            val today = at.toLocalDate().toString()
            val hour = at.hour
            // M5 - the standup starts from what the app already knows about the day, read once per
            // pass and only when some room's standup is due.
            var day: String? = null
            val passStartedMs = System.currentTimeMillis()
            conversations.roomConfigs().forEach { (id, raw) ->
                val config = RoomConfig.decode(raw)
                if (!RoomDaily.standupDue(config, hour, today)) return@forEach
                val conversationId = Uuid.parse(id)
                // His day (to-dos, journal calls to check, open loops, failed jobs) never goes into a
                // room bridged to someone else's Telegram chat: the members would read it out to
                // them. The room is left unmarked, so its standup runs once the bridge is gone.
                if (me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId)) return@forEach
                chatService.initializeConversation(conversationId)
                // Not while the room is busy or waits on an approval: the next hourly run tries
                // again (still inside the standup's window).
                if (!chatService.roomIsCalm(conversationId)) return@forEach
                // Inside WorkManager's ten minutes: past 3 min no new room starts, and a room not
                // started stays unmarked, so the next hourly pass picks it up.
                val waitMs = RoomDaily.standupWaitMs(System.currentTimeMillis() - passStartedMs) ?: return@forEach
                // Marked first, so a retry or an overlapping run never posts two standups.
                chatService.updateConversationState(conversationId) { it.copy(roomConfig = it.roomConfig.copy(lastStandupDay = today)) }
                chatService.persistLiveState(conversationId)
                val known = day ?: runCatching {
                    me.rerere.rikkahub.data.brief.DayContext.gather(commitmentStore, journalStore, jobRunDao, jobs).render()
                }.onFailure { Log.w(TAG, "standup: day context unreadable", it) }.getOrDefault("").also { day = it }
                val ticket = chatService.sendMessageForTurn(
                    conversationId,
                    listOf(UIMessagePart.Text(RoomDaily.STANDUP_TEXT + known.takeIf { it.isNotEmpty() }?.let { "\n\n$it" }.orEmpty())),
                    appOrigin = RoomDaily.STANDUP_ORIGIN,
                )
                // Stay until the standup's own round is done (the process may otherwise be stopped
                // mid-round). "Any job started, then any job ended" could match another run.
                withTimeoutOrNull(waitMs) { ticket.finished.await() }
                Log.i(TAG, "standup posted in $conversationId")
            }
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "standup pass failed", failure)
            Result.success()
        }
    }

    companion object {
        private const val WORK_NAME = "room-standup"

        /** The local time a pass reads its day and hour from; a test pins it. */
        @Volatile
        internal var now: () -> java.time.LocalDateTime = { java.time.LocalDateTime.now() }

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<RoomStandupWorker>(1, TimeUnit.HOURS).build(),
            )
        }

        /** No room has a standup: the hourly check stops waking the phone. */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        /**
         * A room's standup was just switched on ([before] had none, [after] has one): arm the
         * hourly check now instead of at the next app start. True when it armed.
         */
        fun armIfTurnedOn(context: Context, before: RoomConfig, after: RoomConfig): Boolean {
            if (before.standupHour != null || after.standupHour == null) return false
            schedule(context)
            return true
        }
    }
}
