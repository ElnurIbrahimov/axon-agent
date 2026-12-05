package me.rerere.rikkahub.data.email

import android.util.Log
import jakarta.mail.MessagingException
import jakarta.mail.Store
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeUtility
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.eclipse.angus.mail.iap.Argument
import org.eclipse.angus.mail.iap.Response
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.protocol.BODY
import org.eclipse.angus.mail.imap.protocol.BODYSTRUCTURE
import org.eclipse.angus.mail.imap.protocol.ENVELOPE
import org.eclipse.angus.mail.imap.protocol.FLAGS
import org.eclipse.angus.mail.imap.protocol.FetchResponse
import org.eclipse.angus.mail.imap.protocol.IMAPProtocol
import org.eclipse.angus.mail.imap.protocol.IMAPResponse
import org.eclipse.angus.mail.imap.protocol.INTERNALDATE
import org.eclipse.angus.mail.imap.protocol.UID

private const val TAG = "EmailReader"

/**
 * A message as a list shows it. [id] is `folder:uidvalidity:uid`, what email_read takes: a uid
 * names a message only while the folder keeps its UIDVALIDITY.
 */
data class EmailSummary(
    val id: String,
    val from: String,
    val subject: String,
    val date: Date?,
    val unread: Boolean,
    val attachments: Int,
)

/** An attachment by name, type and size only: its content is never fetched. */
data class EmailAttachment(val name: String, val type: String, val sizeBytes: Int)

data class EmailMessage(
    val summary: EmailSummary,
    val to: String,
    val cc: String,
    /** Plain text: the text part, or the HTML part turned into text. */
    val body: String,
    val bodyTruncated: Boolean,
    /** At most [EmailReader.MAX_ATTACHMENTS]; [attachmentsMore] counts the rest. */
    val attachments: List<EmailAttachment>,
    val attachmentsMore: Int = 0,
)

/** What reading one message by its id found. */
sealed interface EmailReadResult {
    data class Found(val message: EmailMessage) : EmailReadResult
    data object NotFound : EmailReadResult

    /** The folder was renumbered since the id was listed (its UIDVALIDITY changed). */
    data object Stale : EmailReadResult
}

/** What a search asks for; null fields are left out. */
data class EmailQuery(
    val unreadOnly: Boolean = false,
    val from: String? = null,
    val subject: String? = null,
    val text: String? = null,
    val since: Date? = null,
)

/**
 * Read-only access to his mailbox. Each call is one connection: log in, open the folder with
 * EXAMINE (read-only: the server changes no flag), then only UID SEARCH and UID FETCH, bodies with
 * BODY.PEEK, then log out. Nothing is ever marked read, moved or deleted, and only the text part
 * of a message is downloaded: attachments and images are listed from its structure, never fetched.
 */
class EmailReader(private val openStore: () -> Store) {

    /** How many messages [folder] holds: what "Test connection" reports. */
    fun count(folder: String = INBOX): Int = withMailbox(folder) { totalMessages }

    /** The newest [limit] messages matching [query] in [folder], newest first. */
    fun search(query: EmailQuery, limit: Int, folder: String = INBOX): List<EmailSummary> = withMailbox(folder) { p ->
        val uids = uidSearch(p, query).sortedDescending().take(limit)
        if (uids.isEmpty()) return@withMailbox emptyList()
        uidFetch(p, uids, "UID FLAGS INTERNALDATE ENVELOPE BODYSTRUCTURE")
            .mapNotNull { summaryOf(folder, uidValidity, it) }
            .sortedByDescending { it.id.substringAfterLast(':').toLongOrNull() ?: 0L }
    }

    /**
     * The message [uid] in [folder], its text capped at [maxChars], while the folder still has the
     * [uidValidity] the id was listed with ([EmailReadResult.Stale] when it does not).
     */
    fun read(folder: String, uidValidity: Long, uid: Long, maxChars: Int): EmailReadResult = withMailbox(folder) { p ->
        if (this.uidValidity != uidValidity) return@withMailbox EmailReadResult.Stale
        // The answer for this uid: a server may send other messages' flag updates first.
        val head = uidFetch(p, listOf(uid), "UID FLAGS INTERNALDATE ENVELOPE BODYSTRUCTURE").firstOrNull { it.uid() == uid }
            ?: return@withMailbox EmailReadResult.NotFound
        val summary = summaryOf(folder, uidValidity, head) ?: return@withMailbox EmailReadResult.NotFound
        val envelope = head.getItem(ENVELOPE::class.java)
        val parts = head.getItem(BODYSTRUCTURE::class.java)?.let(::partsOf).orEmpty()
        val textPart = parts.firstOrNull { !it.attachment && it.type == "text/plain" }
            ?: parts.firstOrNull { !it.attachment && it.type == "text/html" }
        var truncated = false
        val body = textPart?.let { part ->
            val fetchBytes = minOf(maxOf(part.size, 0), MAX_BODY_BYTES)
            val partial = part.size > MAX_BODY_BYTES
            val what = if (partial) "BODY.PEEK[${part.section}]<0.$fetchBytes>" else "BODY.PEEK[${part.section}]"
            val raw = uidFetch(p, listOf(uid), what).firstOrNull { it.uid() == uid }?.getItem(BODY::class.java)
                ?.getByteArrayInputStream()?.readBytes() ?: ByteArray(0)
            val decoded = decodePart(raw, part.encoding, part.charset)
            val text = if (part.type == "text/html") EmailHtml.toText(decoded) else decoded.trim()
            truncated = partial || text.length > maxChars
            text.take(maxChars)
        }.orEmpty()
        val attachments = parts.filter { it.attachment }
        EmailReadResult.Found(
            EmailMessage(
                summary = summary,
                to = addresses(envelope?.to),
                cc = addresses(envelope?.cc),
                body = body,
                bodyTruncated = truncated,
                attachments = attachments.take(MAX_ATTACHMENTS)
                    .map { EmailAttachment((it.name ?: it.type).take(MAX_FIELD_CHARS), it.type, it.decodedSize) },
                attachmentsMore = (attachments.size - MAX_ATTACHMENTS).coerceAtLeast(0),
            ),
        )
    }

    /** Opens [folder] read-only on one connection and runs [block] there; always logs out. */
    private fun <T> withMailbox(folder: String, block: OpenMailbox.(IMAPProtocol) -> T): T {
        val store = openStore()
        try {
            // A closed folder hands its command to the store's own connection: nothing is selected
            // for writing, and closing the store only logs out.
            val door = store.getFolder(INBOX) as IMAPFolder
            @Suppress("UNCHECKED_CAST")
            return door.doCommand { p ->
                val info = p.examine(folder)
                OpenMailbox(info.total, info.uidvalidity).block(p)
            } as T
        } finally {
            try {
                store.close()
            } catch (e: MessagingException) {
                Log.w(TAG, "logout failed", e)
            }
        }
    }

    /** What EXAMINE reported. */
    private class OpenMailbox(val totalMessages: Int, val uidValidity: Long)

    private fun FetchResponse.uid(): Long? = getItem(UID::class.java)?.uid

    private fun uidSearch(p: IMAPProtocol, query: EmailQuery): List<Long> {
        val args = Argument()
        val strings = listOfNotNull(query.from, query.subject, query.text)
        val utf8 = strings.any { s -> s.any { it.code > 0x7f } }
        if (query.unreadOnly) args.writeAtom("UNSEEN")
        query.from?.let { args.writeAtom("FROM").writeString(it, Charsets.UTF_8) }
        query.subject?.let { args.writeAtom("SUBJECT").writeString(it, Charsets.UTF_8) }
        query.text?.let { args.writeAtom("TEXT").writeString(it, Charsets.UTF_8) }
        query.since?.let { args.writeAtom("SINCE").writeAtom(searchDate(it)) }
        if (!query.unreadOnly && strings.isEmpty() && query.since == null) args.writeAtom("ALL")
        val responses = p.command(if (utf8) "UID SEARCH CHARSET UTF-8" else "UID SEARCH", args)
        p.handleResult(responses.last())
        val uids = mutableListOf<Long>()
        responses.filterIsInstance<IMAPResponse>().filter { it.keyEquals("SEARCH") }.forEach { r ->
            while (true) {
                val uid = r.readLong()
                if (uid < 0) break
                uids += uid
            }
        }
        return uids
    }

    private fun uidFetch(p: IMAPProtocol, uids: List<Long>, items: String): List<FetchResponse> {
        val responses: Array<Response> = p.command("UID FETCH ${uids.joinToString(",")} ($items)", null)
        p.handleResult(responses.last())
        return responses.filterIsInstance<FetchResponse>()
    }

    private fun summaryOf(folder: String, uidValidity: Long, r: FetchResponse): EmailSummary? {
        val uid = r.uid() ?: return null
        val envelope = r.getItem(ENVELOPE::class.java)
        val flags = r.getItem(FLAGS::class.java)
        val structure = r.getItem(BODYSTRUCTURE::class.java)
        return EmailSummary(
            id = "$folder:$uidValidity:$uid",
            from = addresses(envelope?.from),
            subject = decodeHeader(envelope?.subject).take(MAX_SUBJECT_CHARS),
            date = envelope?.date ?: r.getItem(INTERNALDATE::class.java)?.date,
            unread = flags?.contains(jakarta.mail.Flags.Flag.SEEN) != true,
            attachments = structure?.let(::partsOf)?.count { it.attachment } ?: 0,
        )
    }

    /** One leaf of a message's structure, with its IMAP section number. */
    private data class Part(
        val section: String,
        val type: String,
        val encoding: String?,
        val charset: String?,
        val size: Int,
        val name: String?,
        val attachment: Boolean,
    ) {
        /** Base64 carries 3 bytes in 4. */
        val decodedSize: Int get() = if (encoding.equals("base64", ignoreCase = true)) size / 4 * 3 else size
    }

    private fun partsOf(structure: BODYSTRUCTURE): List<Part> = buildList {
        fun walk(bs: BODYSTRUCTURE, prefix: String) {
            if (bs.isMulti) {
                bs.bodies.orEmpty().forEachIndexed { i, child -> walk(child, if (prefix.isEmpty()) "${i + 1}" else "$prefix.${i + 1}") }
                return
            }
            val type = "${bs.type.orEmpty()}/${bs.subtype.orEmpty()}".lowercase()
            val name = (bs.dParams?.get("filename") ?: bs.cParams?.get("name"))?.let(::decodeHeader)
            val attachment = bs.disposition.equals("attachment", ignoreCase = true) || name != null ||
                !(type == "text/plain" || type == "text/html")
            add(Part(prefix.ifEmpty { "1" }, type, bs.encoding, bs.cParams?.get("charset"), bs.size, name, attachment))
        }
        walk(structure, "")
    }

    private fun decodePart(raw: ByteArray, encoding: String?, charset: String?): String {
        val bytes = when (encoding?.lowercase()) {
            "base64" -> base64Lenient(raw)
            "quoted-printable" -> try {
                MimeUtility.decode(ByteArrayInputStream(raw), "quoted-printable").readBytes()
            } catch (e: IOException) {
                Log.w(TAG, "quoted-printable part kept as sent", e)
                raw
            } catch (e: MessagingException) {
                Log.w(TAG, "quoted-printable part kept as sent", e)
                raw
            }
            else -> raw
        }
        val cs = charset?.let { name ->
            try {
                Charset.forName(MimeUtility.javaCharset(name))
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "unknown charset $name; read as UTF-8", e)
                null
            }
        } ?: Charsets.UTF_8
        return String(bytes, cs)
    }

    /** Base64 cut anywhere (a capped fetch): only whole groups of four are decoded. */
    private fun base64Lenient(raw: ByteArray): ByteArray {
        val text = String(raw, Charsets.US_ASCII).filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
        val whole = text.substringBefore('=').let { it.take(it.length / 4 * 4) }
        val rest = text.substringBefore('=').drop(whole.length)
        val padded = when (rest.length) {
            2 -> "$rest=="
            3 -> "$rest="
            else -> ""
        }
        return try {
            java.util.Base64.getDecoder().decode(whole + padded)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "unreadable base64 part", e)
            ByteArray(0)
        }
    }

    companion object {
        const val INBOX = "INBOX"
        /** At most this much of a message's text part is downloaded. */
        const val MAX_BODY_BYTES = 512 * 1024
        private const val MAX_SUBJECT_CHARS = 300
        /** A from, to or cc field: at most this many addresses, then "and N more", and this many characters. */
        const val MAX_ADDRESSES = 10
        const val MAX_FIELD_CHARS = 500
        /** At most this many attachments are listed, then "and N more". */
        const val MAX_ATTACHMENTS = 20

        /** A reader for [account]: TLS required, the certificate checked, read-only. */
        fun forAccount(account: EmailAccount): EmailReader = EmailReader {
            EmailSession.connect(
                EmailSession.properties(account.info),
                EmailSession.protocolOf(account.security),
                account.host,
                account.port,
                account.user,
                account.password,
            )
        }

        /**
         * [list] as "Name <address>, …": a mail merge with thousands of visible recipients, or a
         * crafted long name, would flood the result, so at most [MAX_ADDRESSES] addresses, then
         * "and N more", in at most [MAX_FIELD_CHARS] characters.
         */
        internal fun addresses(list: Array<InternetAddress>?): String {
            val all = list.orEmpty()
            val more = all.size - MAX_ADDRESSES
            val suffix = if (more > 0) " and $more more" else ""
            val shown = all.take(MAX_ADDRESSES).joinToString(", ") { a ->
                val personal = a.personal?.takeIf { it.isNotBlank() }
                if (personal != null) "$personal <${a.address}>" else a.address.orEmpty()
            }
            val room = MAX_FIELD_CHARS - suffix.length
            return (if (shown.length > room) shown.take(room - 1) + "…" else shown) + suffix
        }

        internal fun decodeHeader(raw: String?): String = raw?.let {
            try {
                MimeUtility.decodeText(it)
            } catch (e: java.io.UnsupportedEncodingException) {
                Log.w(TAG, "header kept as sent", e)
                it
            }
        }.orEmpty()

        /** IMAP's date for SEARCH SINCE: 1-Dec-2026. */
        internal fun searchDate(date: Date): String = SimpleDateFormat("d-MMM-yyyy", Locale.ENGLISH).format(date)
    }
}
