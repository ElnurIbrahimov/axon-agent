package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.email.EmailAccount
import me.rerere.rikkahub.data.email.EmailAccountLookup
import me.rerere.rikkahub.data.email.EmailMessage
import me.rerere.rikkahub.data.email.EmailQuery
import me.rerere.rikkahub.data.email.EmailReadResult
import me.rerere.rikkahub.data.email.EmailReader
import me.rerere.rikkahub.data.email.EmailSummary
import me.rerere.rikkahub.data.email.classifyEmailFailure

private const val TAG = "EmailTools"

/** The email tools' limits. */
internal object EmailToolLimits {
    const val MAX_LIST = 25
    const val DEFAULT_LIST = 10
    const val MAX_SINCE_DAYS = 30
    const val DEFAULT_SINCE_DAYS = 7
    const val DEFAULT_READ_CHARS = 8_000
    const val MAX_READ_CHARS = 32_000
}

/**
 * Read-only email over IMAP: list unread, search, read one message. The account and its app
 * password come from Settings › Connections › Email; no argument carries a credential, and no
 * result or log line ever holds one. Built only when an account is saved.
 */
internal fun emailTools(
    accounts: EmailAccountLookup,
    readerFor: (EmailAccount) -> EmailReader = EmailReader::forAccount,
): List<Tool> = listOf(emailListUnreadTool(accounts, readerFor), emailSearchTool(accounts, readerFor), emailReadTool(accounts, readerFor))

private fun emailListUnreadTool(accounts: EmailAccountLookup, readerFor: (EmailAccount) -> EmailReader) = Tool(
    name = "email_list_unread",
    description = "List unread email in his mailbox (read-only: nothing is marked read), newest first: " +
        "id, from, subject, date and attachment count. Read one with email_read.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("folder", stringProp("Mailbox folder, default INBOX"))
                put("limit", intProp("How many, default ${EmailToolLimits.DEFAULT_LIST}, at most ${EmailToolLimits.MAX_LIST}"))
                put("since_days", intProp("Only mail from the last N days, default ${EmailToolLimits.DEFAULT_SINCE_DAYS}, at most ${EmailToolLimits.MAX_SINCE_DAYS}"))
            },
        )
    },
    execute = { input ->
        val args = input.jsonObject
        val folder = args.str("folder") ?: EmailReader.INBOX
        val limit = (args.int("limit") ?: EmailToolLimits.DEFAULT_LIST).coerceIn(1, EmailToolLimits.MAX_LIST)
        val days = (args.int("since_days") ?: EmailToolLimits.DEFAULT_SINCE_DAYS).coerceIn(1, EmailToolLimits.MAX_SINCE_DAYS)
        val since = Date.from(LocalDate.now().minusDays(days.toLong()).atStartOfDay(ZoneId.systemDefault()).toInstant())
        withReader(accounts, readerFor) { reader ->
            listPayload(reader.search(EmailQuery(unreadOnly = true, since = since), limit, folder))
        }
    },
)

private fun emailSearchTool(accounts: EmailAccountLookup, readerFor: (EmailAccount) -> EmailReader) = Tool(
    name = "email_search",
    description = "Search his mailbox (read-only) by sender, subject, text and date; newest first. " +
        "Give at least one of from, subject, text or since. Read one with email_read.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("from", stringProp("Part of the sender's name or address"))
                put("subject", stringProp("Part of the subject"))
                put("text", stringProp("Words in the message"))
                put("since", stringProp("Only mail on or after this date, YYYY-MM-DD"))
                put("folder", stringProp("Mailbox folder, default INBOX"))
                put("limit", intProp("How many, default ${EmailToolLimits.DEFAULT_LIST}, at most ${EmailToolLimits.MAX_LIST}"))
            },
        )
    },
    execute = { input ->
        val args = input.jsonObject
        val since = args.str("since")?.let { raw ->
            try {
                Date.from(LocalDate.parse(raw.trim()).atStartOfDay(ZoneId.systemDefault()).toInstant())
            } catch (e: DateTimeParseException) {
                return@Tool errorPayload("bad_date", "since must be a date like 2026-12-01")
            }
        }
        val query = EmailQuery(from = args.str("from"), subject = args.str("subject"), text = args.str("text"), since = since)
        if (query.from == null && query.subject == null && query.text == null && since == null) {
            return@Tool errorPayload("empty_search", "Give from, subject, text or since.")
        }
        val folder = args.str("folder") ?: EmailReader.INBOX
        val limit = (args.int("limit") ?: EmailToolLimits.DEFAULT_LIST).coerceIn(1, EmailToolLimits.MAX_LIST)
        withReader(accounts, readerFor) { reader -> listPayload(reader.search(query, limit, folder)) }
    },
)

private fun emailReadTool(accounts: EmailAccountLookup, readerFor: (EmailAccount) -> EmailReader) = Tool(
    name = "email_read",
    description = "Read one email (read-only: it stays unread) by the id email_list_unread or email_search gave. " +
        "Returns its text (HTML turned into text, links as \"label (domain)\", images never loaded) and its " +
        "attachments by name, type and size only.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", stringProp("The message id exactly as a list gave it, like INBOX:7:4821"))
                put("max_chars", intProp("Most text to return, default ${EmailToolLimits.DEFAULT_READ_CHARS}, at most ${EmailToolLimits.MAX_READ_CHARS}"))
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        val id = args.str("id") ?: return@Tool errorPayload("bad_id", "id is required, like INBOX:7:4821")
        // folder:uidvalidity:uid; a folder name may itself hold ':'.
        val uid = id.substringAfterLast(':', "").toLongOrNull()?.takeIf { it > 0 }
        val rest = id.substringBeforeLast(':', "")
        val uidValidity = rest.substringAfterLast(':', "").toLongOrNull()?.takeIf { it > 0 }
        val folder = rest.substringBeforeLast(':', "").takeIf { it.isNotBlank() }
        if (uid == null || uidValidity == null || folder == null) {
            return@Tool errorPayload("bad_id", "id looks like INBOX:7:4821, exactly as a list gave it")
        }
        val maxChars = (args.int("max_chars") ?: EmailToolLimits.DEFAULT_READ_CHARS).coerceIn(200, EmailToolLimits.MAX_READ_CHARS)
        withReader(accounts, readerFor) { reader ->
            when (val result = reader.read(folder, uidValidity, uid, maxChars)) {
                is EmailReadResult.Found -> messagePayload(result.message)
                EmailReadResult.NotFound -> errorJson("not_found", "No message $id.")
                EmailReadResult.Stale -> errorJson("stale_id", "This email list is out of date; list again.")
            }
        }
    },
)

/** Opens the saved account and runs [block] off the main thread; a failure is a code and plain words, never the server's text. */
private suspend fun withReader(
    accounts: EmailAccountLookup,
    readerFor: (EmailAccount) -> EmailReader,
    block: (EmailReader) -> JsonObject,
): List<UIMessagePart> {
    val account = withContext(Dispatchers.IO) { accounts.account() }
        ?: return errorPayload("no_email_account", "No email account is set up (Settings › Connections › Email), or this phone can't open its password.")
    val payload = try {
        withContext(Dispatchers.IO) { block(readerFor(account)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val failure = classifyEmailFailure(e)
        // The failure's class only: a server's text can echo what was sent.
        Log.w(TAG, "email read failed: ${failure.code} (${e.javaClass.simpleName})")
        errorJson(failure.code, failureWords(failure.code))
    }
    return listOf(UIMessagePart.Text(payload.toString()))
}

private fun failureWords(code: String): String = when (code) {
    "wrong_app_password" -> "The mail server refused the login: check the app password in Settings › Connections › Email."
    "imap_off" -> "IMAP is off for this account; turn it on in the mail provider's settings."
    "tls_problem" -> "The secure connection to the mail server failed."
    "server_unreachable" -> "Couldn't reach the mail server."
    else -> "Reading the mailbox failed."
}

private val ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME

private fun iso(date: Date?): String? = date?.toInstant()?.atZone(ZoneId.systemDefault())?.format(ISO)

private fun listPayload(messages: List<EmailSummary>): JsonObject = buildJsonObject {
    put("count", messages.size)
    putJsonArray("messages") {
        messages.forEach { m ->
            addJsonObject {
                put("id", m.id)
                put("from", m.from)
                put("subject", m.subject)
                iso(m.date)?.let { put("date", it) }
                put("unread", m.unread)
                if (m.attachments > 0) put("attachments", m.attachments)
            }
        }
    }
}

private fun messagePayload(m: EmailMessage): JsonObject = buildJsonObject {
    put("id", m.summary.id)
    put("from", m.summary.from)
    if (m.to.isNotEmpty()) put("to", m.to)
    if (m.cc.isNotEmpty()) put("cc", m.cc)
    put("subject", m.summary.subject)
    iso(m.summary.date)?.let { put("date", it) }
    put("unread", m.summary.unread)
    put("body", m.body)
    if (m.bodyTruncated) put("truncated", true)
    if (m.attachments.isNotEmpty()) {
        putJsonArray("attachments") {
            m.attachments.forEach { a ->
                addJsonObject {
                    put("name", a.name)
                    put("type", a.type)
                    put("size_bytes", a.sizeBytes)
                }
            }
        }
    }
    if (m.attachmentsMore > 0) put("attachments_more", "and ${m.attachmentsMore} more")
}

private fun errorJson(code: String, detail: String): JsonObject = buildJsonObject {
    put("error", code)
    put("detail", detail)
}

private fun errorPayload(code: String, detail: String): List<UIMessagePart> = listOf(UIMessagePart.Text(errorJson(code, detail).toString()))

private fun stringProp(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun intProp(description: String) = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
