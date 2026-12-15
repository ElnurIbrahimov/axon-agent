package me.rerere.rikkahub.data.ai.tools.local

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.OutwardActions
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.ui.components.message.tools.approvalSentence
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * web_fetch speaks GET, HEAD, POST, PUT, PATCH and DELETE. Anything but GET and HEAD writes: it
 * runs only in a run he is present for (an in-app chat or his Telegram chat), counts as outward,
 * asks every time ("Allow in this chat" covers reads only) and its card says what it sends where.
 *
 * A plain-http loopback server stands in for the API; the private-address guard is swapped out so
 * the test can reach it.
 */
class WebFetchMethodsTest {

    private val server = Server()

    @After
    fun tearDown() = server.close()

    private fun tool(allowWrite: Boolean): Tool =
        webFetchTool(OkHttpClient(), allowWrite = allowWrite, egressGuard = { guarded, _ -> guarded })

    private fun Tool.run(args: String): JsonObject = runBlocking {
        Json.parseToJsonElement(
            execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().joinToString { it.text },
        ).jsonObject
    }

    private fun JsonObject.error() = this["error"]?.jsonPrimitive?.content

    // A name, not the literal: the literal pre-check is not part of the swapped-out guard.
    private val base get() = "http://localhost:${server.port}"

    @Test
    fun writeMethodsRefusedUnattended() {
        val cron = Uuid.random()
        HeadlessConversations.mark(cron)
        try {
            val job = ToolInvocationContext(callerConversationId = cron.toString(), isHeadless = true)
            val fetch = tool(allowWrite = isInteractiveCaller(job))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE", "delete")) {
                val reply = fetch.run("""{"url":"$base/api/x","method":"$method","body":"{}"}""")
                assertEquals(reply.toString(), "write_blocked_unattended", reply.error())
            }
            assertTrue("nothing was sent", server.requests.isEmpty())
            // Reads still run.
            assertNull(fetch.run("""{"url":"$base/api/x"}""").error())
            assertNull(fetch.run("""{"url":"$base/api/x","method":"HEAD"}""").error())
            assertEquals(listOf("GET", "HEAD"), server.requests.map { it.method })
        } finally {
            HeadlessConversations.unmark(cron)
        }
        // A run with no conversation (a workflow, a direct-mode job) too.
        assertFalse(isInteractiveCaller(ToolInvocationContext(isHeadless = true)))
        // An unknown method is still refused as before.
        assertEquals("bad_method", tool(allowWrite = true).run("""{"url":"$base/x","method":"TRACE"}""").error())
    }

    @Test
    fun telegramMayPost() {
        val telegram = Uuid.random()
        HeadlessConversations.markOwnerChannel(telegram)
        // His own private chat with the bot (TelegramBotService marks it when chatId == ownerChatId()).
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(telegram)
        try {
            val owner = ToolInvocationContext(callerConversationId = telegram.toString(), isHeadless = true, isOwnerChannel = true)
            val fetch = tool(allowWrite = isInteractiveCaller(owner))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
                val reply = fetch.run("""{"url":"$base/api/lights","method":"$method","body":"{\"on\":true}","headers":{"Content-Type":"application/json"}}""")
                assertNull(reply.toString(), reply.error())
                assertEquals(200, reply["status"]?.jsonPrimitive?.content?.toInt())
            }
            assertEquals(listOf("POST", "PUT", "PATCH", "DELETE"), server.requests.map { it.method })
            assertTrue(server.requests.all { it.body == """{"on":true}""" && it.headers["content-type"] == "application/json" })
            // HEAD answers with its headers.
            val head = fetch.run("""{"url":"$base/api/lights","method":"HEAD"}""")
            assertEquals("HEAD", server.requests.last().method)
            assertTrue(head.toString(), head["headers"] != null)
        } finally {
            HeadlessConversations.unmark(telegram)
        }
        // An in-app chat writes too.
        assertTrue(isInteractiveCaller(ToolInvocationContext(callerConversationId = Uuid.random().toString())))
    }

    // ---- Fix round 1, m2: "his Telegram chat" is only his own private chat with the bot ---------

    private val lan = listOf("nas.lan", "192.168.1.20")
    private val github = me.rerere.rikkahub.data.datastore.secure.HttpKey("github", "ghp_Secret123", listOf("api.github.com"))
    private val keys = object : me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup {
        override fun list() = listOf(me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo(github.name, github.hosts))
        override fun get(name: String) = github.takeIf { name == it.name }
    }

    private fun telegramChat(ownerDm: Boolean, block: (ToolInvocationContext) -> Unit) {
        val chat = Uuid.random()
        HeadlessConversations.markOwnerChannel(chat)
        if (ownerDm) me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(chat)
        try {
            block(ToolInvocationContext(callerConversationId = chat.toString(), isHeadless = true, isOwnerChannel = true))
        } finally {
            HeadlessConversations.unmark(chat)
        }
    }

    @Test
    fun whitelistedGroupChatNotOwnerForLanWritesKeys() {
        // A whitelisted group, or a second whitelisted person: approvals still reach a whitelisted
        // tapper, but nobody there is him, so his network, writes and keys stay off.
        telegramChat(ownerDm = false) { group ->
            assertFalse(isInteractiveCaller(group))
            assertTrue(me.rerere.common.net.hostIsBlockedLiteral("192.168.1.20", me.rerere.rikkahub.data.ai.net.egressPolicyFor(lan, group).startingAt("192.168.1.20")))
            assertEquals(
                "write_blocked_unattended",
                tool(allowWrite = isInteractiveCaller(group)).run("""{"url":"$base/api/x","method":"POST"}""").error(),
            )
            assertNull("no keys", webFetchKeysFor(group, keys))
            assertFalse(webFetchKeyedCallGate(group)(Json.parseToJsonElement("""{"url":"https://api.github.com/user"}""")))
        }
        assertTrue("nothing was sent", server.requests.isEmpty())
    }

    @Test
    fun ownerPrivateChatKeepsThem() {
        telegramChat(ownerDm = true) { owner ->
            assertTrue(isInteractiveCaller(owner))
            assertFalse(me.rerere.common.net.hostIsBlockedLiteral("192.168.1.20", me.rerere.rikkahub.data.ai.net.egressPolicyFor(lan, owner).startingAt("192.168.1.20")))
            assertNull(tool(allowWrite = isInteractiveCaller(owner)).run("""{"url":"$base/api/x","method":"POST"}""").error())
            assertEquals(keys, webFetchKeysFor(owner, keys))
            assertTrue(webFetchKeyedCallGate(owner)(Json.parseToJsonElement("""{"url":"https://api.github.com/user"}""")))
        }
    }

    @Test
    fun chatGrantExcludesWriteMethods() {
        for (method in listOf("POST", "PUT", "PATCH", "DELETE", "post")) {
            val call = """{"url":"http://nas.lan/api/x","method":"$method"}"""
            assertFalse(method, ToolApprovalDefaults.chatGrantCovers("web_fetch", call))
            assertTrue(
                "a grant pauses for it even with nothing else going on",
                ToolApprovalDefaults.grantPaused("web_fetch", call, shellReviewSuspends = false, outsideText = false, tripwire = false),
            )
            assertTrue("every write method is outward", OutwardActions.actsOutwardOrLasts("web_fetch", call))
        }
        for (call in listOf("""{"url":"http://nas.lan/api/x"}""", """{"url":"http://nas.lan/api/x","method":"GET"}""", """{"url":"http://nas.lan/api/x","method":"head"}""")) {
            assertTrue(call, ToolApprovalDefaults.chatGrantCovers("web_fetch", call))
            assertFalse(call, ToolApprovalDefaults.grantPaused("web_fetch", call, shellReviewSuspends = false, outsideText = false, tripwire = false))
            // A read of a link the turn showed (T1: an unseen one carries data in its path).
            assertFalse(call, OutwardActions.actsOutwardOrLasts("web_fetch", call, OutwardActions.Seen(text = "see http://nas.lan/api/x")))
        }
        // Other tools' grants are unchanged.
        assertTrue(ToolApprovalDefaults.chatGrantCovers("web_extract", """{"url":"https://x.com"}"""))

        // The card says what it sends where, and that it can't be taken back.
        val delete = approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"http://nas.lan/api/v1/items/42?force=1","method":"delete"}"""))
        assertEquals("Send DELETE to nas.lan /api/v1/items/42", delete.text)
        assertTrue(delete.irreversible)
        val get = approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"http://nas.lan/api/status"}"""))
        assertEquals("GET nas.lan", get.text)
        assertFalse(get.irreversible)
        // Fix round 1, m6: a write names the port when it isn't the default one (nas.lan's Docker
        // API is not its web UI); an entry still covers every port.
        val docker = approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"http://nas.lan:2375/containers/create","method":"POST"}"""))
        assertEquals("Send POST to nas.lan:2375 /containers/create", docker.text)
        val v6 = approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"http://[fd00::5]:8080/x","method":"PUT"}"""))
        assertEquals("Send PUT to [fd00::5]:8080 /x", v6.text)
        val https = approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"https://nas.lan:443/x","method":"PATCH"}"""))
        assertEquals("Send PATCH to nas.lan /x", https.text)
    }

    /** Fix round 1, m9: the description says what YOLO does with a write, not "ask every time". */
    @Test
    fun descriptionSaysWhatYoloDoesWithAWrite() {
        val description = tool(allowWrite = true).description
        assertFalse(description, description.contains("ask every time"))
        assertTrue(description, description.contains("unless YOLO is on"))
        assertTrue(description, description.contains("a chat grant covers only GET and HEAD"))
    }

    /**
     * Fix round 1, m8: web_fetch binds his My servers policy to the call's first host before it
     * builds the guarded client, so a public page can't redirect into his network (dropping the
     * binding used to keep every test green).
     */
    @Test
    fun chainBindingStartsAtTheCallsFirstHost() {
        val mine = me.rerere.rikkahub.data.ai.net.EgressPolicy.myServers(
            me.rerere.rikkahub.data.ai.net.MyServers.entries(listOf("nas.lan", "nas2.lan")), interactive = true,
        )
        var captured: me.rerere.rikkahub.data.ai.net.EgressPolicy? = null
        // The seam records the policy and answers itself, so nothing goes to the network.
        val fetch = webFetchTool(
            OkHttpClient(),
            egressGuard = { client, policy ->
                captured = policy
                client.newBuilder().addInterceptor { chain ->
                    okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200).message("OK").body(okhttp3.ResponseBody.Companion.run { "ok".toResponseBody() }).build()
                }.build()
            },
            egress = mine,
        )
        fetch.run("""{"url":"https://example.com/page"}""")
        assertFalse("a chain that starts on a public page", captured!!.isMyServer("nas.lan"))
        fetch.run("""{"url":"http://nas.lan/api"}""")
        assertTrue("a chain that starts on his server", captured!!.isMyServer("nas2.lan"))
    }

    /** M6: a JSON answer read raw with no max_chars comes back up to 32 KB of characters, not 8 KB. */
    @Test
    fun jsonRawCapRaised() {
        val fetch = tool(allowWrite = true)
        fun body(reply: JsonObject) = reply["body"]?.jsonPrimitive?.content.orEmpty()
        fun truncated(reply: JsonObject) = reply["truncated"]?.jsonPrimitive?.content

        val json = "[" + (1..2_500).joinToString(",") { """{"id":$it}""" } + "]" // ~22,000 characters
        server.body = json
        for (type in listOf("application/json", "application/json; charset=utf-8", "application/problem+json", "text/json")) {
            server.contentType = type
            val reply = fetch.run("""{"url":"$base/api/items"}""")
            assertEquals(type, json, body(reply))
            assertEquals(type, "false", truncated(reply))
        }

        // Past 32 KB it pages like any raw read.
        val big = "[" + (1..5_000).joinToString(",") { """{"id":$it}""" } + "]" // ~49,000 characters
        server.body = big
        server.contentType = "application/vnd.api+json"
        val first = fetch.run("""{"url":"$base/api/items"}""")
        assertEquals(WEB_FETCH_EXTRACT_CAP, body(first).length)
        assertEquals("true", truncated(first))
        assertEquals(WEB_FETCH_EXTRACT_CAP.toString(), first["next_start_index"]?.jsonPrimitive?.content)

        // A max_chars he (or the model) set wins; other content types keep 8 KB.
        server.contentType = "application/json"
        assertEquals(1_000, body(fetch.run("""{"url":"$base/api/items","max_chars":1000}""")).length)
        // Fix round 1, m4: an explicit max_chars on a JSON answer may go up to 32 KB too (it was
        // clamped to 8 KB before the content type was known: fewer characters than leaving it out).
        assertEquals(20_000, body(fetch.run("""{"url":"$base/api/items","max_chars":20000}""")).length)
        assertEquals(WEB_FETCH_EXTRACT_CAP, body(fetch.run("""{"url":"$base/api/items","max_chars":90000}""")).length)
        server.contentType = "text/plain"
        assertEquals("other raw bodies keep 8 KB", WEB_FETCH_BODY_CAP, body(fetch.run("""{"url":"$base/api/items","max_chars":20000}""")).length)
        server.contentType = "text/html; charset=utf-8"
        assertEquals(WEB_FETCH_BODY_CAP, body(fetch.run("""{"url":"$base/page"}""")).length)
        server.contentType = "application/jsonp"
        assertEquals(WEB_FETCH_BODY_CAP, body(fetch.run("""{"url":"$base/page"}""")).length)
    }

    /** One-connection-at-a-time HTTP server: records method, headers and body; replies 200. */
    private class Server : AutoCloseable {
        data class Received(val method: String, val path: String, val headers: Map<String, String>, val body: String)

        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<Received>()

        @Volatile
        var contentType = "text/plain; charset=utf-8"

        @Volatile
        var body = "fine"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (e: IOException) {
                        break
                    }
                    try {
                        client.use { serve(it) }
                    } catch (e: IOException) {
                        // A client that hangs up early is not a failure here.
                    }
                }
            }
        }

        private fun InputStream.line(): String {
            val sb = StringBuilder()
            while (true) {
                val c = read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }

        private fun serve(s: Socket) {
            val input = s.getInputStream()
            val first = input.line()
            if (first.isBlank()) return
            val (method, path) = first.split(' ').let { it[0] to it[1] }
            val headers = linkedMapOf<String, String>()
            while (true) {
                val l = input.line()
                if (l.isEmpty()) break
                headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val bytes = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bytes, read, length - read)
                if (n < 0) break
                read += n
            }
            requests += Received(method, path, headers, String(bytes))
            val out = body.toByteArray()
            val head = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().apply {
                write(head.toByteArray())
                if (method != "HEAD") write(out)
                flush()
            }
        }

        override fun close() = socket.close()
    }
}
