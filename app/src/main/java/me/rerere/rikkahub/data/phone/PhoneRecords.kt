package me.rerere.rikkahub.data.phone

import android.Manifest
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper

private const val TAG = "PhoneRecords"

/** One call-log row. [direction] is [PhoneRecords.IN], [PhoneRecords.OUT] or [PhoneRecords.MISSED]. */
data class CallRecord(val number: String, val name: String?, val direction: String, val atMs: Long, val durationS: Long)

/** One SMS. [direction] is [PhoneRecords.IN] or [PhoneRecords.OUT]; [name] when contacts resolve it. */
data class SmsRecord(val address: String, val name: String?, val direction: String, val atMs: Long)

/** One calendar occurrence. */
data class CalendarInstance(val title: String, val beginMs: Long, val endMs: Long, val canceled: Boolean)

/**
 * Read-only access to the phone's own records for the evidence probes. Every read returns null
 * when its permission is missing (or the provider refuses): "I wasn't watching", never "nothing
 * happened".
 */
interface PhoneRecordSource {
    fun callsBetween(fromMs: Long, toMs: Long, limit: Int): List<CallRecord>?
    fun smsBetween(fromMs: Long, toMs: Long, limit: Int): List<SmsRecord>?
    fun calendarBetween(fromMs: Long, toMs: Long, limit: Int): List<CalendarInstance>?
}

/**
 * The call log, SMS and calendar reads the probes share, with the same columns, permission checks
 * and SecurityException handling as the list_call_log / list_sms_inbox / calendar_query tools.
 */
class PhoneRecords(private val context: Context) : PhoneRecordSource {

    override fun callsBetween(fromMs: Long, toMs: Long, limit: Int): List<CallRecord>? {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALL_LOG))) return null
        val uri = CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("limit", limit.toString()).build()
        return read("call log") {
            val out = mutableListOf<CallRecord>()
            context.contentResolver.query(
                uri,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} <= ?",
                arrayOf(fromMs.toString(), toMs.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                val numIdx = c.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val nameIdx = c.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val typeIdx = c.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val dateIdx = c.getColumnIndexOrThrow(CallLog.Calls.DATE)
                val durIdx = c.getColumnIndexOrThrow(CallLog.Calls.DURATION)
                while (c.moveToNext() && out.size < limit) {
                    out += CallRecord(
                        number = c.getString(numIdx).orEmpty(),
                        name = c.getString(nameIdx)?.takeIf { it.isNotEmpty() },
                        direction = callDirection(c.getInt(typeIdx)),
                        atMs = c.getLong(dateIdx),
                        durationS = c.getLong(durIdx),
                    )
                }
            }
            out
        }
    }

    override fun smsBetween(fromMs: Long, toMs: Long, limit: Int): List<SmsRecord>? {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_SMS))) return null
        val uri = Telephony.Sms.CONTENT_URI.buildUpon().appendQueryParameter("limit", limit.toString()).build()
        val rows = read("sms") {
            val out = mutableListOf<SmsRecord>()
            context.contentResolver.query(
                uri,
                arrayOf("address", "date", "type"),
                "date >= ? AND date <= ? AND type IN (?, ?)",
                arrayOf(
                    fromMs.toString(),
                    toMs.toString(),
                    Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                    Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                ),
                "date DESC",
            )?.use { c ->
                val addrIdx = c.getColumnIndexOrThrow("address")
                val dateIdx = c.getColumnIndexOrThrow("date")
                val typeIdx = c.getColumnIndexOrThrow("type")
                while (c.moveToNext() && out.size < limit) {
                    val direction = if (c.getInt(typeIdx) == Telephony.Sms.MESSAGE_TYPE_SENT) OUT else IN
                    out += SmsRecord(c.getString(addrIdx).orEmpty(), null, direction, c.getLong(dateIdx))
                }
            }
            out
        } ?: return null
        // Names come from contacts, when that permission is there too (SMS rows hold numbers only).
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CONTACTS))) return rows
        val names = rows.map { it.address }.filter { it.isNotBlank() }.distinct().take(MAX_NAME_LOOKUPS)
            .associateWith { contactName(it) }
        return rows.map { it.copy(name = names[it.address]) }
    }

    override fun calendarBetween(fromMs: Long, toMs: Long, limit: Int): List<CalendarInstance>? {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALENDAR))) return null
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(fromMs.toString())
            .appendPath(toMs.toString())
            .build()
        return read("calendar") {
            val out = mutableListOf<CalendarInstance>()
            context.contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.STATUS,
                ),
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    out += CalendarInstance(
                        title = c.getString(0).orEmpty(),
                        beginMs = c.getLong(1),
                        endMs = c.getLong(2),
                        canceled = !c.isNull(3) && c.getInt(3) == CalendarContract.Events.STATUS_CANCELED,
                    )
                }
            }
            out
        }
    }

    private fun contactName(number: String): String? = read("contact lookup") {
        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        context.contentResolver.query(lookup, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    /** A provider read; a refused permission or a broken provider is logged and reads as not watching. */
    private fun <T> read(what: String, block: () -> T): T? = try {
        block()
    } catch (e: SecurityException) {
        Log.w(TAG, "$what: permission refused", e)
        null
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "$what: provider rejected the query", e)
        null
    } catch (e: IllegalStateException) {
        Log.w(TAG, "$what: provider read failed", e)
        null
    }

    companion object {
        const val IN = "in"
        const val OUT = "out"
        const val MISSED = "missed"

        /** Rows a probe reads from one provider at most. */
        const val MAX_ROWS = 500

        private const val MAX_NAME_LOOKUPS = 50

        internal fun callDirection(type: Int): String = when (type) {
            CallLog.Calls.INCOMING_TYPE -> IN
            CallLog.Calls.OUTGOING_TYPE -> OUT
            else -> MISSED
        }

        /**
         * Whether a record of [name] / [number] is the [query] contact: the same number (last seven
         * digits) when the query is a number, else every word of the query as a whole word of the
         * name, folded ("İlqar" is "ilqar"; "Ali" is not "Alina").
         */
        fun contactMatches(query: String, name: String?, number: String?): Boolean {
            val queryDigits = query.filter { it.isDigit() }
            if (queryDigits.length >= MIN_NUMBER_DIGITS) {
                val digits = number.orEmpty().filter { it.isDigit() }
                return digits.length >= MIN_NUMBER_DIGITS && digits.takeLast(NUMBER_SUFFIX) == queryDigits.takeLast(NUMBER_SUFFIX)
            }
            val wanted = words(query)
            if (wanted.isEmpty() || name.isNullOrBlank()) return false
            val have = words(name).toSet()
            return wanted.all { it in have }
        }

        private fun words(text: String): List<String> =
            foldForMatch(text).split(' ', '\t', ',', '.', '-', '(', ')', '"', '\'').filter { it.isNotEmpty() }

        private const val MIN_NUMBER_DIGITS = 6
        private const val NUMBER_SUFFIX = 7
    }
}
