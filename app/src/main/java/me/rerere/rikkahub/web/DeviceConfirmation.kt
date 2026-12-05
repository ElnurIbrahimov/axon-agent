package me.rerere.rikkahub.web

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import java.util.UUID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.DeviceConfirmationReceiver
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.web.dto.DeviceConfirmationRequiredResponse

/**
 * Device-side confirmation for destructive web actions.
 *
 * The web companion can delete files and conversations and rewrite device-global settings,
 * and a paired browser previously only needed the shared password to do it: one phished or
 * sniffed credential was enough to destroy phone data from a laptop. Destructive routes now
 * require a second factor living on the phone itself: the request answers 428 with a
 * confirmation id, the phone posts a notification with Approve/Deny, and only a request
 * carrying `X-Device-Confirmation: <approved id>` executes. The id is single-use and
 * expires after two minutes, so an old page cannot replay it.
 *
 * The gate is deliberately in-memory (process singleton): a confirmation only makes sense
 * while the phone is answering, and an app restart invalidating pending confirmations is
 * the fail-closed behaviour we want.
 */
internal enum class DeviceConfirmationState { PENDING, APPROVED, DENIED, UNKNOWN }

internal class DeviceConfirmationGate(
    private val ttlMillis: Long = TTL_MILLIS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal data class Pending(
        val id: String,
        val action: String,
        val detail: String,
        val createdAt: Long,
        /** What the approval is bound to when the shown detail is not unique (an id, a body hash). */
        val key: String? = null,
    ) {
        /**
         * What this approval actually authorized. `take` used to consume
         * any approved id for ANY guarded route, so one tap on "Delete file" unlocked a
         * conversation delete (or a tool approval) for the rest of the TTL.
         */
        val binding: String get() = "$action|${key ?: detail}"
    }

    /** A decision remembers the request it was made for. */
    internal data class Decision(
        val approved: Boolean,
        val createdAt: Long,
        val binding: String,
    )

    private val lock = Any()
    private val pending = LinkedHashMap<String, Pending>()
    private val decided = LinkedHashMap<String, Decision>()

    /** Registers a pending confirmation and returns its single-use id. */
    fun request(action: String, detail: String, key: String? = null): String = synchronized(lock) {
        pruneExpired()
        while (pending.size >= maxEntries) {
            val oldest = pending.keys.firstOrNull() ?: break
            pending.remove(oldest)
        }
        val id = UUID.randomUUID().toString().take(12)
        pending[id] = Pending(id, action, detail.take(MAX_DETAIL_CHARS), now(), key)
        id
    }

    /** True when a PENDING id became APPROVED. Unknown/expired ids are a no-op. */
    fun approve(id: String): Boolean = synchronized(lock) {
        pruneExpired()
        val entry = pending.remove(id) ?: return@synchronized false
        decided[id] = Decision(true, entry.createdAt, entry.binding)
        trimDecided()
        true
    }

    /** True when a PENDING id became DENIED. */
    fun deny(id: String): Boolean = synchronized(lock) {
        pruneExpired()
        val entry = pending.remove(id) ?: return@synchronized false
        decided[id] = Decision(false, entry.createdAt, entry.binding)
        trimDecided()
        true
    }

    fun state(id: String): DeviceConfirmationState = synchronized(lock) {
        pruneExpired()
        when {
            id in pending -> DeviceConfirmationState.PENDING
            decided[id]?.approved == true -> DeviceConfirmationState.APPROVED
            decided[id]?.approved == false -> DeviceConfirmationState.DENIED
            else -> DeviceConfirmationState.UNKNOWN
        }
    }

    /**
     * Consumes an approved id exactly once; false for pending/denied/unknown/expired ids, and false
     * when [binding] does not match the request the approval was given for.
     *
     * The binding is mandatory: an approval is consent for ONE action on
     * ONE resource, so a stolen or replayed id cannot be spent on a different route. The id is
     * consumed either way, so a mismatch cannot be retried.
     */
    fun take(id: String, binding: String): Boolean = synchronized(lock) {
        pruneExpired()
        val decision = decided.remove(id) ?: return@synchronized false
        decision.approved && decision.binding == binding
    }

    /**
     * The binding a guarded route must present: the exact action + detail it asked about. The
     * request keeps only the first [MAX_DETAIL_CHARS] of the detail, so the binding cuts it the
     * same way; otherwise a longer detail could never be approved.
     */
    fun bindingOf(action: String, detail: String, key: String? = null): String =
        "$action|${key ?: detail.take(MAX_DETAIL_CHARS)}"

    /** Test/introspection seam: currently outstanding pending ids. */
    internal fun pendingIds(): List<String> = synchronized(lock) {
        pruneExpired()
        pending.keys.toList()
    }

    private fun pruneExpired() {
        val cutoff = now() - ttlMillis
        pending.values.filter { it.createdAt < cutoff }.map { it.id }.forEach(pending::remove)
        decided.entries.removeAll { (_, value) -> value.createdAt < cutoff }
    }

    private fun trimDecided() {
        while (decided.size > maxEntries) {
            val oldest = decided.keys.firstOrNull() ?: break
            decided.remove(oldest)
        }
    }

    private companion object {
        const val TTL_MILLIS = 2L * 60_000L
        const val MAX_ENTRIES = 10
        const val MAX_DETAIL_CHARS = 160
    }
}

/**
 * Process-wide gate shared by the Ktor server and the notification receiver (they run in the
 * same app process). The receiver flips a pending request to approved/denied; the browser's
 * retried request then consumes it.
 */
internal object DeviceConfirmationHub {
    val gate = DeviceConfirmationGate()

    /** Header carrying an approved confirmation id on the retried request. */
    const val HEADER = "X-Device-Confirmation"
    const val ACTION = "me.rerere.rikkahub.DEVICE_CONFIRMATION"
    const val EXTRA_ID = "confirmation_id"
    const val EXTRA_APPROVE = "confirmation_approve"
}

/**
 * Route guard: true when this call may proceed (carries a just-consumed approval). On a
 * miss it posts the phone notification and answers 428 with the confirmation id, and
 * returns false so the caller stops without touching the resource.
 */
internal suspend fun ApplicationCall.requireDeviceConfirmation(
    context: Context,
    action: String,
    detail: String,
    /**
     * Binds the approval to exactly this resource or request when [detail] (what the phone shows)
     * is not unique: a conversation's id, a hash of the body that will be applied.
     */
    key: String? = null,
): Boolean {
    val provided = request.headers[DeviceConfirmationHub.HEADER]
    if (provided != null && DeviceConfirmationHub.gate.take(provided.trim(), DeviceConfirmationHub.gate.bindingOf(action, detail, key))) {
        return true
    }
    val id = DeviceConfirmationHub.gate.request(action, detail, key)
    notifyDeviceConfirmation(context, id, action, detail)
    respond(
        HttpStatusCode(428, "Precondition Required"),
        DeviceConfirmationRequiredResponse(
            error = "Device confirmation required on your phone",
            code = 428,
            confirmationId = id,
            action = action,
        ),
    )
    return false
}

private fun notifyDeviceConfirmation(context: Context, id: String, action: String, detail: String) {
    val approveIntent = PendingIntent.getBroadcast(
        context,
        id.hashCode(),
        Intent(context, DeviceConfirmationReceiver::class.java).apply {
            this.action = DeviceConfirmationHub.ACTION
            putExtra(DeviceConfirmationHub.EXTRA_ID, id)
            putExtra(DeviceConfirmationHub.EXTRA_APPROVE, true)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val denyIntent = PendingIntent.getBroadcast(
        context,
        id.hashCode() + 1,
        Intent(context, DeviceConfirmationReceiver::class.java).apply {
            this.action = DeviceConfirmationHub.ACTION
            putExtra(DeviceConfirmationHub.EXTRA_ID, id)
            putExtra(DeviceConfirmationHub.EXTRA_APPROVE, false)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    context.sendNotification(
        channelId = WEB_CONFIRMATION_CHANNEL_ID,
        notificationId = id.hashCode(),
    ) {
        title = context.getString(R.string.device_confirmation_title)
        content = context.getString(R.string.device_confirmation_content, action, detail)
        autoCancel = true
        actions = listOf(
            // Android 12+ asks for the unlock before it sends a locked tap on Approve; the
            // receiver refuses one that still arrives while locked.
            NotificationCompat.Action.Builder(
                R.drawable.ic_stat_rikkahub,
                context.getString(R.string.device_confirmation_approve),
                approveIntent,
            ).setAuthenticationRequired(true).build(),
            NotificationCompat.Action(
                R.drawable.ic_stat_rikkahub,
                context.getString(R.string.device_confirmation_deny),
                denyIntent,
            ),
        )
    }
}

/** Cancels the phone notification after the decision (called by the receiver). */
internal fun clearDeviceConfirmationNotification(context: Context, id: String) {
    context.cancelNotification(id.hashCode())
}

/** Channel used for confirmation prompts (created alongside the web-server channel). */
internal const val WEB_CONFIRMATION_CHANNEL_ID = "web_device_confirmation"
