package me.rerere.rikkahub.data.email

import android.app.Application
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.concurrent.thread
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.TOOL_FAMILIES
import me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolPolicyClass
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import me.rerere.rikkahub.data.ai.tools.local.emailTools
import me.rerere.rikkahub.data.ai.tools.local.execTool
import me.rerere.rikkahub.service.chat.headlessPerCallConsentBlock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The three email tools against a small IMAP server on 127.0.0.1: they only ever examine the
 * mailbox, search and fetch (bodies with BODY.PEEK), so nothing is marked read; a message comes
 * back as capped text with its attachments named, never downloaded; and the app password shows up
 * nowhere but the login.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmailToolsTest {

    private val user = "me@example.org"
    private val password = "pass-7731-secret"
    private val tracker = ServerSocket(0, 5, InetAddress.getLoopbackAddress()).apply { soTimeout = 200 }
    private val trackerHits = AtomicInteger()
    private val trackerThread = thread(isDaemon = true) {
        while (!tracker.isClosed) {
            try {
                tracker.accept().use { trackerHits.incrementAndGet() }
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: java.io.IOException) {
                break
            }
        }
    }
    private val pdf = "PDF-SECRET-CONTENT-7731".toByteArray()
    private val longBody = "Quarterly numbers follow. ".repeat(2_000)
    private lateinit var server: FakeImapServer
    private val conv = Uuid.random()

    @Before
    fun setUp() {
        ShadowLog.clear()
        server = FakeImapServer(password, mails())
    }

    @After
    fun tearDown() {
        server.close()
        tracker.close()
        trackerThread.join(1_000)
        HeadlessConversations.unmark(conv)
    }

    private fun env(name: String, mailbox: String, subject: String) =
        """("Tue, 01 Dec 2026 09:00:00 +0000" "$subject" (("$name" NIL "$mailbox" "example.com")) (("$name" NIL "$mailbox" "example.com")) (("$name" NIL "$mailbox" "example.com")) (("Me" NIL "me" "example.org")) NIL NIL NIL "<$mailbox@example.com>")"""

    private fun plain(size: Int, encoding: String = "7BIT") = """("TEXT" "PLAIN" ("CHARSET" "UTF-8") NIL NIL "$encoding" $size 1 NIL NIL NIL NIL)"""

    private fun mails(): List<FakeImapServer.Mail> {
        val lunch = "Lunch at 1? Bring the report.".toByteArray()
        val qp = "Invoice attached =E2=80=94 thanks!".toByteArray()
        val html = "<p>Invoice <b>attached</b></p>".toByteArray()
        val pdf64 = Base64.getMimeEncoder().encode(pdf)
        val png64 = Base64.getMimeEncoder().encode(ByteArray(64) { it.toByte() })
        val promo = """
            <html><head><style>p{color:red}</style></head><body>
            <img src="http://127.0.0.1:${tracker.localPort}/pixel.png" width="1" height="1">
            <p>Hello,<br>our sale ends today.</p>
            <p><a href="https://www.shop.example.com/deal?id=1&amp;utm=x">See the deal</a></p>
            </body></html>
        """.trimIndent().toByteArray()
        val long = longBody.toByteArray()
        val mixed = "(((" +
            plain(qp.size, "QUOTED-PRINTABLE").removePrefix("(").removeSuffix(")") + ")" +
            """("TEXT" "HTML" ("CHARSET" "UTF-8") NIL NIL "7BIT" ${html.size} 1 NIL NIL NIL NIL) "ALTERNATIVE" ("BOUNDARY" "alt") NIL NIL NIL)""" +
            """("APPLICATION" "PDF" ("NAME" "invoice.pdf") NIL NIL "BASE64" ${pdf64.size} NIL ("ATTACHMENT" ("FILENAME" "invoice.pdf")) NIL NIL)""" +
            """("IMAGE" "PNG" ("NAME" "logo.png") "<logo@example.com>" NIL "BASE64" ${png64.size} NIL ("INLINE" ("FILENAME" "logo.png")) NIL NIL)""" +
            """ "MIXED" ("BOUNDARY" "mix") NIL NIL NIL)"""
        return listOf(
            FakeImapServer.Mail(101, false, env("Alice", "alice", "Lunch?"), plain(lunch.size), mapOf("1" to lunch), "alice Lunch? ${String(lunch)}"),
            FakeImapServer.Mail(102, true, env("Bob", "bob", "Done"), plain(2), mapOf("1" to "ok".toByteArray()), "bob Done ok"),
            FakeImapServer.Mail(
                103, false, env("Billing", "billing", "Your invoice"), mixed,
                mapOf("1.1" to qp, "1.2" to html, "2" to pdf64, "3" to png64), "billing Your invoice",
            ),
            FakeImapServer.Mail(
                104, false, env("Shop", "deals", "Sale ends today"),
                """("TEXT" "HTML" ("CHARSET" "UTF-8") NIL NIL "7BIT" ${promo.size} 5 NIL NIL NIL NIL)""",
                mapOf("1" to promo), "deals Sale ends today",
            ),
            FakeImapServer.Mail(105, false, env("Finance", "finance", "Q4 report"), plain(long.size), mapOf("1" to long), "finance Q4 report"),
            // A mail merge: a 600-character sender name, 15 visible recipients, 25 attachments.
            FakeImapServer.Mail(
                106, true,
                """("Tue, 01 Dec 2026 09:00:00 +0000" "Offer" (("${"Z".repeat(600)}" NIL "spam" "example.com")) NIL NIL (""" +
                    (1..15).joinToString("") { """(NIL NIL "r$it" "example.com")""" } + """) NIL NIL NIL "<spam@example.com>")""",
                "(" + plain(2) + (1..25).joinToString("") {
                    """("APPLICATION" "OCTET-STREAM" ("NAME" "f$it.bin") NIL NIL "BASE64" 100 NIL ("ATTACHMENT" ("FILENAME" "f$it.bin")) NIL NIL)"""
                } + """ "MIXED" ("BOUNDARY" "b") NIL NIL NIL)""",
                mapOf("1" to "hi".toByteArray()), "spam Offer",
            ),
        )
    }

    @Test
    fun headerAndAttachmentFieldsCapped() {
        val read = run("email_read", """{"id":"INBOX:7:106"}""")
        val to = read["to"]!!.jsonPrimitive.content
        assertTrue(to, to.startsWith("r1@example.com, r2@example.com"))
        assertTrue(to, to.endsWith("and 5 more"))
        assertEquals("at most 10 addresses", 10, to.substringBefore(" and ").split(", ").size)
        assertTrue("from capped", read["from"]!!.jsonPrimitive.content.length <= 500)
        assertEquals(20, read["attachments"]!!.jsonArray.size)
        assertEquals("and 5 more", read["attachments_more"]!!.jsonPrimitive.content)
        val row = run("email_search", """{"subject":"Offer"}""")["messages"]!!.jsonArray.single().jsonObject
        assertTrue("every list row too", row["from"]!!.jsonPrimitive.content.length <= 500)
    }

    private fun accounts(pass: String = password) = object : EmailAccountLookup {
        override fun info() = EmailAccountInfo("127.0.0.1", server.port, EmailSecurity.STARTTLS, user)
        override fun account() = EmailAccount("127.0.0.1", server.port, EmailSecurity.STARTTLS, user, pass)
    }

    /** The tools over plain IMAP to the local server: the read-only session settings, no TLS. */
    private fun tools(pass: String = password) = emailTools(accounts(pass)) { account ->
        EmailReader {
            EmailSession.connect(
                EmailSession.readOnlyProperties("imap", account.host, account.port),
                "imap", account.host, account.port, account.user, account.password,
            )
        }
    }.associateBy { it.name }

    private fun run(tool: String, args: String = "{}", pass: String = password): JsonObject =
        Json.parseToJsonElement(execTool(tools(pass).getValue(tool), args)).jsonObject

    private fun readAll() {
        run("email_list_unread")
        run("email_search", """{"from":"alice"}""")
        listOf(101, 103, 104, 105).forEach { run("email_read", """{"id":"INBOX:7:$it"}""") }
    }

    @Test
    fun imapTranscriptReadOnly() {
        readAll()
        val allowed = setOf("CAPABILITY", "LOGIN", "EXAMINE", "UID SEARCH", "UID FETCH", "NOOP", "LOGOUT")
        assertTrue(server.commands.toString(), server.commands.toSet().all { it in allowed })
        assertTrue("the mailbox is examined, never selected", "EXAMINE" in server.commands)
    }

    @Test
    fun noSeenFlagSet() {
        readAll()
        assertEquals("every unread message is still unread", listOf(101L, 103L, 104L, 105L), server.mails.filter { !it.seen }.map { it.uid })
        val bodyFetches = server.lines.filter { "BODY[" in it.uppercase() || "BODY.PEEK[" in it.uppercase() }
        assertTrue(bodyFetches.isNotEmpty())
        assertTrue(bodyFetches.toString(), bodyFetches.all { "BODY.PEEK[" in it.uppercase() })
    }

    @Test
    fun listAndSearch() {
        val unread = run("email_list_unread")
        val ids = unread["messages"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals("newest first, unread only", listOf("INBOX:7:105", "INBOX:7:104", "INBOX:7:103", "INBOX:7:101"), ids)
        val first = unread["messages"]!!.jsonArray.last().jsonObject
        assertEquals("Alice <alice@example.com>", first["from"]!!.jsonPrimitive.content)
        assertEquals("Lunch?", first["subject"]!!.jsonPrimitive.content)

        val found = run("email_search", """{"from":"alice"}""")["messages"]!!.jsonArray
        assertEquals(listOf("INBOX:7:101"), found.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals("empty_search", run("email_search")["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun staleIdRefused() {
        // The folder was renumbered since the list (UIDVALIDITY 7 now, 8 in the id): never another message.
        val stale = run("email_read", """{"id":"INBOX:8:101"}""")
        assertEquals("stale_id", stale["error"]!!.jsonPrimitive.content)
        assertTrue(stale.toString(), "out of date" in stale["detail"]!!.jsonPrimitive.content)
        assertFalse("nothing fetched", server.lines.any { "UID FETCH" in it.uppercase() })
    }

    @Test
    fun unsolicitedFetchIgnored() {
        // A server may send a flag update for another message before the answer: the read takes
        // the response whose UID is the one asked for.
        server.unsolicitedFetch = true
        val read = run("email_read", """{"id":"INBOX:7:101"}""")
        assertEquals(read.toString(), "Lunch at 1? Bring the report.", read["body"]!!.jsonPrimitive.content)
        assertEquals("INBOX:7:101", read["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun attachmentsNamesOnly() {
        val read = run("email_read", """{"id":"INBOX:7:103"}""")
        assertEquals("the plain part, decoded", "Invoice attached — thanks!", read["body"]!!.jsonPrimitive.content)
        val attachments = read["attachments"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("invoice.pdf", "logo.png"), attachments.map { it["name"]!!.jsonPrimitive.content })
        assertEquals(listOf("application/pdf", "image/png"), attachments.map { it["type"]!!.jsonPrimitive.content })
        assertTrue(attachments.all { it["size_bytes"]!!.jsonPrimitive.content.toInt() > 0 })
        val text = read.toString()
        assertFalse("the attachment is never in the result", "PDF-SECRET" in text || Base64.getEncoder().encodeToString(pdf) in text)
        val fetched = server.lines.filter { "BODY.PEEK[" in it.uppercase() }
        assertEquals("only the text part is downloaded", listOf("1.1"), fetched.map { it.substringAfter("BODY.PEEK[").substringBefore(']') })
    }

    @Test
    fun bodyCapped() {
        val capped = run("email_read", """{"id":"INBOX:7:105"}""")
        assertEquals(8_000, capped["body"]!!.jsonPrimitive.content.length)
        assertEquals(true, capped["truncated"]!!.jsonPrimitive.content.toBoolean())
        val asked = run("email_read", """{"id":"INBOX:7:105","max_chars":100000}""")
        assertEquals("at most 32K", 32_000, asked["body"]!!.jsonPrimitive.content.length)
        assertEquals("not_found", run("email_read", """{"id":"INBOX:7:999"}""")["error"]!!.jsonPrimitive.content)
        assertEquals("bad_id", run("email_read", """{"id":"105"}""")["error"]!!.jsonPrimitive.content)
        assertEquals("the old two-part form is refused", "bad_id", run("email_read", """{"id":"INBOX:105"}""")["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun htmlRemoteImagesNotFetched() {
        val body = run("email_read", """{"id":"INBOX:7:104"}""")["body"]!!.jsonPrimitive.content
        assertTrue(body, "See the deal (shop.example.com)" in body)
        assertTrue(body, "our sale ends today." in body)
        assertFalse("no image, no style", "pixel.png" in body || "color:red" in body)
        assertFalse("the link's tracking query is not shown", "utm" in body)
        Thread.sleep(300)
        assertEquals("the remote image was never fetched", 0, trackerHits.get())
    }

    @Test
    fun provenanceEmail() {
        listOf("email_list_unread", "email_search", "email_read").forEach {
            assertEquals("email", ToolResultProvenance.sourceOf(it))
        }
        // Outside text: the turn's grants pause and YOLO's tripwire trips after it.
        val turn = listOf(UIMessage.user("anything new?"), toolMessage("email_read", """{"id":"INBOX:7:101"}"""))
        assertEquals("email_read", ShellRisk.untrustedSourceThisTurn(turn))
    }

    @Test
    fun emailCountsAsPersonalRead() {
        val read = toolPart("email_read", """{"id":"INBOX:7:101"}""")
        assertTrue(ShellRisk.readsPersonalData(read))
        assertTrue(ShellRisk.seenThisTurn(listOf(UIMessage.user("anything new?"), toolMessage("email_list_unread", "{}"))).personalRead)
        assertTrue("one of the personal data reads", TOOL_FAMILIES.getValue("personal data reads").containsAll(EMAIL_TOOLS))
    }

    @Test
    fun unattendedRefusedWithoutPin() {
        EMAIL_TOOLS.forEach { name ->
            assertEquals(ToolPolicyClass.REMOTE_READ, TOOL_POLICY_CLASSES[name])
            assertFalse("$name runs unattended only through a pin", ToolApprovalDefaults.allowedUnattended(name))
            assertTrue("$name may be a read pin", name in ToolApprovalDefaults.PIN_READ_TOOLS)
        }
        HeadlessConversations.mark(conv)
        assertTrue("refused unattended without a pin", headlessPerCallConsentBlock(conv, "email_list_unread", "{}"))
        HeadlessConversations.grantToolName(conv, "email_list_unread")
        HeadlessConversations.markSealed(conv)
        assertFalse("its read pin lets it run, any arguments", headlessPerCallConsentBlock(conv, "email_list_unread", """{"limit":5}"""))
        assertTrue("the pin names one tool", headlessPerCallConsentBlock(conv, "email_read", """{"id":"INBOX:7:1"}"""))
    }

    @Test
    fun approvalInAChat() {
        // Like SMS and contacts: each call asks in a chat, "Allow in this chat" at most.
        EMAIL_TOOLS.forEach { name ->
            assertTrue(ToolApprovalDefaults.requiresApproval(name))
            assertFalse(ToolApprovalDefaults.allowsAlwaysAllow(name))
        }
    }

    @Test
    fun passwordNeverInResultsOrLogs() {
        val angus = Logger.getLogger("org.eclipse.angus")
        val records = mutableListOf<String>()
        val capture = object : Handler() {
            override fun publish(record: LogRecord) {
                records += listOfNotNull(record.message, record.thrown?.toString(), record.parameters?.joinToString()).joinToString(" ")
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        // The library's own logging fully on: even then the login is never traced.
        angus.level = Level.ALL
        angus.addHandler(capture)
        try {
            val outputs = mutableListOf<String>()
            outputs += run("email_list_unread").toString()
            outputs += run("email_read", """{"id":"INBOX:7:101"}""").toString()
            val wrong = run("email_list_unread", pass = "wrong-$password")
            outputs += wrong.toString()
            assertEquals("wrong_app_password", wrong["error"]!!.jsonPrimitive.content)
            assertTrue(outputs.none { password in it })
            val logs = ShadowLog.getLogs().map { "${it.msg} ${it.throwable}" }
            assertTrue(logs.toString(), logs.none { password in it })
            assertTrue(records.toString(), records.none { password in it })
            assertFalse(accounts().account().toString().contains(password))
            assertTrue("no tool takes a credential", tools().values.none { t -> t.parameters()?.toString()?.contains("password") == true })
        } finally {
            angus.removeHandler(capture)
            angus.level = null
        }
    }

    private fun toolPart(name: String, input: String) = UIMessagePart.Tool(
        toolCallId = "call-$name",
        toolName = name,
        input = input,
        output = listOf(UIMessagePart.Text("""{"messages":[]}""")),
    )

    private fun toolMessage(name: String, input: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(toolPart(name, input)))

    private companion object {
        val EMAIL_TOOLS = listOf("email_list_unread", "email_search", "email_read")
    }
}
