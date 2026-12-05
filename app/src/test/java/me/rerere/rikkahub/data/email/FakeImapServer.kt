package me.rerere.rikkahub.data.email

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A small IMAP server on 127.0.0.1 for the email tests: enough of IMAP4rev1 for a login, EXAMINE,
 * UID SEARCH and UID FETCH (ENVELOPE, BODYSTRUCTURE, BODY.PEEK[section]). It records every command
 * the client sends, and marks a message seen when a fetch would (a non-PEEK BODY[]) or a STORE
 * asks to, so a test sees whether anything was changed. Never reached over the network.
 */
internal class FakeImapServer(private val password: String, val mails: List<Mail>) : AutoCloseable {

    /** One message: [envelope] and [structure] are IMAP's own syntax; [sections] the raw part bytes by section. */
    class Mail(
        val uid: Long,
        @Volatile var seen: Boolean,
        val envelope: String,
        val structure: String,
        val sections: Map<String, ByteArray>,
        /** What UID SEARCH FROM/SUBJECT/TEXT matches against. */
        val searchable: String,
    )

    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    /** Each command's name as sent ("LOGIN", "EXAMINE", "UID FETCH", …), in order. */
    val commands = CopyOnWriteArrayList<String>()

    /** Each command line as sent, the LOGIN password replaced. */
    val lines = CopyOnWriteArrayList<String>()

    /** Before each UID FETCH answer, an unsolicited flag update for another message (as servers may send). */
    @Volatile var unsolicitedFetch = false

    private val worker = thread(isDaemon = true, name = "fake-imap") {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: java.io.IOException) {
                break
            }
            thread(isDaemon = true, name = "fake-imap-conn") { serve(socket) }
        }
    }

    private fun serve(socket: Socket) = socket.use { s ->
        val input = BufferedInputStream(s.getInputStream())
        val out = s.getOutputStream()
        out.line("* OK [CAPABILITY IMAP4rev1] fake ready")
        while (true) {
            val line = input.readLine() ?: return
            val tag = line.substringBefore(' ')
            val rest = line.substringAfter(' ', "")
            val upper = rest.uppercase()
            val name = if (upper.startsWith("UID ")) "UID " + upper.removePrefix("UID ").substringBefore(' ') else upper.substringBefore(' ')
            commands += name
            lines += if (name == "LOGIN") line.replace(password, "***") else line
            when (name) {
                "CAPABILITY" -> {
                    out.line("* CAPABILITY IMAP4rev1")
                    out.line("$tag OK CAPABILITY completed")
                }
                "LOGIN" -> {
                    val args = imapStrings(rest.substringAfter(' '))
                    if (args.getOrNull(1) == password) {
                        out.line("$tag OK [CAPABILITY IMAP4rev1] LOGIN completed")
                    } else {
                        out.line("$tag NO [AUTHENTICATIONFAILED] Invalid credentials (Failure)")
                    }
                }
                "EXAMINE" -> {
                    out.line("* FLAGS (\\Answered \\Flagged \\Deleted \\Seen \\Draft)")
                    out.line("* OK [PERMANENTFLAGS ()] No permanent flags permitted")
                    out.line("* ${mails.size} EXISTS")
                    out.line("* 0 RECENT")
                    out.line("* OK [UIDVALIDITY 7] UIDs valid")
                    out.line("* OK [UIDNEXT ${(mails.maxOfOrNull { it.uid } ?: 0) + 1}] next")
                    out.line("$tag OK [READ-ONLY] EXAMINE completed")
                }
                "UID SEARCH" -> {
                    out.line("* SEARCH " + search(rest.substringAfter(' ').substringAfter(' ')).joinToString(" "))
                    out.line("$tag OK SEARCH completed")
                }
                "UID FETCH" -> {
                    fetch(rest.substringAfter(' ').substringAfter(' '), out)
                    out.line("$tag OK FETCH completed")
                }
                "UID STORE", "STORE" -> {
                    if ("\\SEEN" in upper) mails.forEach { it.seen = true }
                    out.line("$tag OK STORE completed")
                }
                "NOOP" -> out.line("$tag OK NOOP completed")
                "LOGOUT" -> {
                    out.line("* BYE logging out")
                    out.line("$tag OK LOGOUT completed")
                    return
                }
                else -> out.line("$tag BAD not supported here")
            }
        }
    }

    private fun search(criteria: String): List<Long> {
        val tokens = imapStrings(criteria)
        var result = mails.toList()
        var i = 0
        while (i < tokens.size) {
            when (tokens[i].uppercase()) {
                "UNSEEN" -> result = result.filter { !it.seen }
                "FROM", "SUBJECT", "TEXT" -> {
                    val needle = tokens.getOrNull(++i).orEmpty().lowercase()
                    result = result.filter { needle in it.searchable.lowercase() }
                }
                "SINCE" -> i++ // every fixture is recent
            }
            i++
        }
        return result.map { it.uid }
    }

    private fun fetch(spec: String, out: OutputStream) {
        if (unsolicitedFetch) out.line("* ${mails.size} FETCH (FLAGS (\\Seen))")
        val set = spec.substringBefore(' ')
        val items = spec.substringAfter(' ').removePrefix("(").removeSuffix(")")
        val uids = set.split(',').mapNotNull { it.toLongOrNull() }
        uids.forEach { uid ->
            val index = mails.indexOfFirst { it.uid == uid }
            if (index < 0) return@forEach
            val mail = mails[index]
            val head = StringBuilder("* ${index + 1} FETCH (UID $uid")
            val upper = items.uppercase()
            if ("FLAGS" in upper) head.append(if (mail.seen) " FLAGS (\\Seen)" else " FLAGS ()")
            if ("INTERNALDATE" in upper) head.append(" INTERNALDATE \"01-Dec-2026 09:00:00 +0000\"")
            if ("ENVELOPE" in upper) head.append(" ENVELOPE ").append(mail.envelope)
            if ("BODYSTRUCTURE" in upper) head.append(" BODYSTRUCTURE ").append(mail.structure)
            val body = Regex("BODY(\\.PEEK)?\\[([0-9.]*)\\](<(\\d+)\\.(\\d+)>)?", RegexOption.IGNORE_CASE).find(items)
            if (body == null) {
                out.line("$head)")
                return@forEach
            }
            if (body.groupValues[1].isEmpty()) mail.seen = true
            val section = body.groupValues[2]
            var bytes = mail.sections[section] ?: ByteArray(0)
            val origin = body.groupValues[4].takeIf { it.isNotEmpty() }
            if (origin != null) bytes = bytes.copyOfRange(0, minOf(bytes.size, body.groupValues[5].toInt()))
            head.append(" BODY[$section]").append(if (origin != null) "<$origin>" else "").append(" {${bytes.size}}\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.line(")")
        }
    }

    override fun close() {
        server.close()
        worker.join(2_000)
    }

    private fun OutputStream.line(text: String) {
        write((text + "\r\n").toByteArray(Charsets.UTF_8))
        flush()
    }

    private fun BufferedInputStream.readLine(): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return buf.toString(Charsets.UTF_8.name()).removeSuffix("\r")
            buf.write(b)
        }
    }

    companion object {
        /** IMAP atoms and quoted strings, in order (enough for LOGIN and SEARCH arguments). */
        fun imapStrings(text: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < text.length) {
                when {
                    text[i] == ' ' -> i++
                    text[i] == '"' -> {
                        val sb = StringBuilder()
                        i++
                        while (i < text.length && text[i] != '"') {
                            if (text[i] == '\\' && i + 1 < text.length) i++
                            sb.append(text[i])
                            i++
                        }
                        i++
                        out += sb.toString()
                    }
                    else -> {
                        val end = text.indexOf(' ', i).let { if (it < 0) text.length else it }
                        out += text.substring(i, end)
                        i = end
                    }
                }
            }
            return out
        }
    }
}
