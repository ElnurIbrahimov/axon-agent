package me.rerere.rikkahub.data.telegram

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

private const val TAG = "TelegramOwnerDelivery"

/** ScheduledJobEntity.deliverTo for a job whose answer the app sends to his Telegram chat. */
const val DELIVER_TO_TELEGRAM = "telegram"

/** Whether the app sends [job]'s answer to his Telegram chat after a run that ended [outcome]. */
internal fun deliversToOwnerTelegram(job: me.rerere.rikkahub.data.db.entity.ScheduledJobEntity, outcome: String): Boolean =
    outcome == "success" && job.deliverTo == DELIVER_TO_TELEGRAM

/**
 * The app, not the model, sends a finished job's answer to his own Telegram bot chat (a job with
 * deliverTo = "telegram"). The recipient is always [TelegramBotConfig.ownerChatId]; the message
 * is plain text, `[<job name>]` then the reply, capped at [MAX_CHARS], with link previews off and
 * no attachments. One message per run, at most [DAILY_CAP] a day across all jobs. The model's
 * telegram_send_message stays refused in unattended runs.
 *
 * [deliver] answers the value the run row's `delivery` column records.
 */
class TelegramOwnerDelivery(
    private val config: suspend () -> TelegramBotConfig,
    /** Sends a sendMessage body ([sendMessageBody]); production: TelegramBotClient.sendPrepared. */
    private val send: suspend (JsonObject) -> Unit,
    /** Deliveries sent since a moment (rows with delivery = 'sent'). */
    private val sentSince: suspend (Long) -> Int,
) {
    /** Check, send and record are one step, so two runs finishing together can't both pass at 29. */
    private val lock = kotlinx.coroutines.sync.Mutex()

    /** Delivers and hands the result to [record] (the run row's delivery column) before the next one checks the cap. */
    suspend fun deliver(
        jobName: String,
        reply: String,
        nowMs: Long = System.currentTimeMillis(),
        record: suspend (String) -> Unit = {},
    ): String = lock.withLock { attempt(jobName, reply, nowMs).also { record(it) } }

    private suspend fun attempt(jobName: String, reply: String, nowMs: Long): String {
        val cfg = config()
        val chat = cfg.takeIf { it.isUsable }?.ownerChatId() ?: return SKIPPED_NO_OWNER_CHAT
        if (sentSince(me.rerere.rikkahub.service.dailyCapStartMs(nowMs)) >= DAILY_CAP) return SKIPPED_DAILY_CAP
        return try {
            send(sendMessageBody(chat, ownerDeliveryText(jobName, reply)))
            SENT
        } catch (e: IOException) {
            Log.w(TAG, "job answer not delivered to Telegram", e)
            FAILED
        } catch (e: TelegramApiException) {
            Log.w(TAG, "job answer refused by Telegram", e)
            FAILED
        } catch (e: kotlinx.serialization.SerializationException) {
            Log.w(TAG, "Telegram's answer was unreadable", e)
            FAILED
        }
    }

    companion object {
        const val SENT = "sent"
        const val SKIPPED_NO_OWNER_CHAT = "skipped_no_owner_chat"
        const val SKIPPED_DAILY_CAP = "skipped_daily_cap"
        const val FAILED = "failed"
        const val DAILY_CAP = 30
        const val MAX_CHARS = 3_500

        /** `[<job name>]` then the reply, at most [MAX_CHARS] characters, never cutting an emoji in half. */
        fun ownerDeliveryText(jobName: String, reply: String): String {
            val text = "[$jobName]\n" + reply.trim().ifEmpty { "Done." }
            if (text.length <= MAX_CHARS) return text
            var cut = MAX_CHARS - 1
            if (text[cut - 1].isHighSurrogate()) cut--
            return text.take(cut) + "…"
        }
    }
}
