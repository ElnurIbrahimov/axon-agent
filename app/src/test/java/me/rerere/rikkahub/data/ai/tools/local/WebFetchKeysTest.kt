package me.rerere.rikkahub.data.ai.tools.local

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.net.FilledSecrets
import me.rerere.rikkahub.data.ai.net.MyServerEntry
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.secure.HttpKey
import me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo
import me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup
import me.rerere.rikkahub.ui.components.message.tools.approvalSentence
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * web_fetch fills `{{key:NAME}}` from Settings › Keys inside execute, after approval: only in the
 * URL path/query or a header value, only for the key's own hosts (every redirect hop included),
 * and the value is masked back to the placeholder in everything the chat or the request log sees.
 *
 * A tiny loopback server stands in for the API, over TLS with a throwaway certificate for
 * `localhost` and `127.0.0.1` (keys only travel over https); the private-address guard is swapped
 * out so the test can reach it as `localhost` (and `127.0.0.1` for a cross-host redirect).
 */
class WebFetchKeysTest {

    private val server = TinyServer(LoopbackTls.serverContext)
    private val base get() = "https://localhost:${server.port}"

    /** A plain-http server, for the cleartext cases. */
    private val plain = TinyServer(null)

    @After
    fun tearDown() {
        server.close()
        plain.close()
        Logging.setRequestLoggingEnabled(false)
        Logging.clear()
    }

    companion object {
        private var conscrypt: Pair<Provider, Int>? = null

        /**
         * A Robolectric test earlier in the same test JVM puts Conscrypt first in the JVM-wide
         * provider list and leaves it there. Then the loopback server's TLS is Conscrypt's, whose
         * server handshake fails on this JDK (it reflects into java.net, which is not opened), and
         * even the JDK's own TLS breaks (its curve table picks up Conscrypt's EC parameters). So
         * this class runs on the JDK's providers and puts Conscrypt back afterwards.
         */
        @JvmStatic
        @BeforeClass
        fun jdkProvidersOnly() {
            val providers = Security.getProviders()
            val index = providers.indexOfFirst { it.name == "Conscrypt" }
            if (index >= 0) {
                conscrypt = providers[index] to index + 1
                Security.removeProvider("Conscrypt")
            }
        }

        @JvmStatic
        @AfterClass
        fun restoreProviders() {
            conscrypt?.let { (provider, position) -> Security.insertProviderAt(provider, position) }
            conscrypt = null
        }
    }

    private class Keys(vararg keys: HttpKey) : HttpKeyLookup {
        private val byName = keys.associateBy { it.name }
        override fun list() = byName.values.map { HttpKeyInfo(it.name, it.hosts) }
        override fun get(name: String) = byName[name]
    }

    private fun tool(keys: HttpKeyLookup, client: OkHttpClient = LoopbackTls.client().build()): Tool =
        webFetchTool(client, keys = keys, egressGuard = { guarded, _ -> guarded })

    private fun Tool.run(input: JsonElement): String = runBlocking {
        execute(input).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
    }

    private fun error(reply: String) = Json.parseToJsonElement(reply).jsonObject["error"]?.jsonPrimitive?.content

    private val github = HttpKey("github", "ghp_Secret123", listOf("localhost"))

    @Test
    fun storedInputKeepsPlaceholder() {
        server.reply { TinyServer.Reply(200, body = "fine") }
        val input = Json.parseToJsonElement(
            """{"url":"$base/repos?token={{key:github}}","headers":{"X-Api":"{{key:github}}"},"include_headers":true}""",
        )

        val reply = tool(Keys(github)).run(input)

        val sent = server.requests.single()
        assertEquals("the server got the real value", "ghp_Secret123", sent.headers["x-api"])
        assertTrue(sent.path, sent.path.endsWith("token=ghp_Secret123"))
        assertTrue("the stored call keeps the placeholder", input.toString().contains("{{key:github}}"))
        assertFalse(input.toString().contains("ghp_Secret123"))
        assertFalse("the result never carries the value: $reply", reply.contains("ghp_Secret123"))
        assertTrue(reply, reply.contains("token={{key:github}}"))
    }

    @Test
    fun keyOnUnboundHostRefused() {
        val boundElsewhere = HttpKey("github", "ghp_Secret123", listOf("api.github.com"))

        val reply = tool(Keys(boundElsewhere)).run(Json.parseToJsonElement("""{"url":"$base/x","headers":{"Authorization":"token {{key:github}}"}}"""))

        assertEquals(reply, "key_host_refused", error(reply))
        assertTrue("nothing was sent", server.requests.isEmpty())
    }

    @Test
    fun keyInBodyRefused() {
        val keys = Keys(github)
        fun call(json: String) = error(tool(keys).run(Json.parseToJsonElement(json)))

        assertEquals("key_placement_refused", call("""{"url":"$base/x","method":"POST","body":"token={{key:github}}"}"""))
        assertEquals("key_placement_refused", call("""{"url":"https://{{key:github}}.localhost:${server.port}/x"}"""))
        assertEquals("key_placement_refused", call("""{"url":"https://u:{{key:github}}@localhost:${server.port}/x"}"""))
        assertEquals("key_placement_refused", call("""{"url":"$base/x","headers":{"X-{{key:github}}":"1"}}"""))
        assertEquals("key_placement_refused", call("""{"url":"$base/x#{{key:github}}"}"""))
        assertEquals("unknown_key", call("""{"url":"$base/x?k={{key:nope}}"}"""))
        assertTrue("nothing was sent", server.requests.isEmpty())
    }

    @Test
    fun crossHostRedirectWithKeyRefused() {
        server.reply { req ->
            if (req.path == "/start") TinyServer.Reply(302, mapOf("Location" to "https://127.0.0.1:${server.port}/landing"))
            else TinyServer.Reply(200, body = "landed")
        }

        val reply = tool(Keys(github)).run(Json.parseToJsonElement("""{"url":"$base/start","headers":{"X-Api":"{{key:github}}"}}"""))

        assertEquals(reply, "key_redirect_refused", error(reply))
        assertEquals("the other host never got the key", listOf("/start"), server.requests.map { it.path })
        assertFalse(reply.contains("ghp_Secret123"))
    }

    @Test
    fun httpUrlWithKeyRefused() {
        val local = HttpKey("github", "ghp_Secret123", listOf("localhost"))

        val reply = tool(Keys(local)).run(
            Json.parseToJsonElement("""{"url":"http://localhost:${plain.port}/x","headers":{"X-Api":"{{key:github}}"}}"""),
        )

        assertEquals(reply, "key_requires_https", error(reply))
        assertTrue("nothing went out in cleartext", plain.requests.isEmpty())
    }

    /**
     * Group S ruling: a filled key goes over plain http only to a host on his My servers list, in a
     * run that may reach it; every other http host, a redirect hop included, gets key_requires_https.
     * (`localhost` can't be typed into the list; it is put straight into the policy here so the
     * loopback test server can stand in for his NAS.)
     */
    @Test
    fun keyOverPlainHttpOnlyToMyServer() {
        val local = HttpKey("nas", "nas_Secret123", listOf("localhost", "127.0.0.1"))
        val mine = EgressPolicy.myServers(listOf(MyServerEntry.Name("localhost")), interactive = true)
        fun fetch(egress: EgressPolicy, path: String) = webFetchTool(
            OkHttpClient(), keys = Keys(local), egressGuard = { guarded, _ -> guarded }, egress = egress,
        ).run(Json.parseToJsonElement("""{"url":"http://localhost:${plain.port}$path","headers":{"X-Api":"{{key:nas}}"}}"""))
        plain.reply { received ->
            if (received.path == "/hop") TinyServer.Reply(302, mapOf("Location" to "http://127.0.0.1:${plain.port}/landing"))
            else TinyServer.Reply(200, body = "fine")
        }

        val listed = fetch(mine, "/x")
        assertNull(listed, error(listed))
        assertEquals("his listed server got the key over http", "nas_Secret123", plain.requests.single().headers["x-api"])
        assertFalse(listed.contains("nas_Secret123"))

        for (egress in listOf(EgressPolicy.PUBLIC_ONLY, EgressPolicy.myServers(listOf(MyServerEntry.Name("localhost")), interactive = false))) {
            val reply = fetch(egress, "/y")
            assertEquals(reply, "key_requires_https", error(reply))
        }
        assertEquals("nothing else went out in cleartext", 1, plain.requests.size)

        // A listed server redirecting over http to a host that is not listed: the hop is refused.
        val redirected = fetch(mine, "/hop")
        assertEquals(redirected, "key_requires_https", error(redirected))
        assertEquals(listOf("/x", "/hop"), plain.requests.map { it.path })
    }

    // ---- Fix round 1, I1: plain http only on a direct route to a private address ----------------

    private val nasKey = HttpKey("nas", "nas_Secret123", listOf("localhost"))
    private val listedLocalhost = EgressPolicy.myServers(listOf(MyServerEntry.Name("localhost")), interactive = true)

    @Test
    fun httpKeyToListedPrivateAllowed() {
        // Straight to the loopback test server (a private address), listed: the key goes.
        plain.reply { TinyServer.Reply(200, body = "fine") }
        val reply = webFetchTool(OkHttpClient(), keys = Keys(nasKey), egressGuard = { guarded, _ -> guarded }, egress = listedLocalhost)
            .run(Json.parseToJsonElement("""{"url":"http://localhost:${plain.port}/x","headers":{"X-Api":"{{key:nas}}"}}"""))
        assertNull(reply, error(reply))
        assertEquals("nas_Secret123", plain.requests.single().headers["x-api"])
    }

    @Test
    fun httpKeyThroughProxyRefused() {
        // A listed name on a proxied route: the proxy (here the plain server) would read the key.
        plain.reply { TinyServer.Reply(200, body = "fine") }
        val proxied = OkHttpClient.Builder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), plain.port)))
            .build()
        val reply = webFetchTool(proxied, keys = Keys(nasKey), egressGuard = { guarded, _ -> guarded }, egress = listedLocalhost)
            .run(Json.parseToJsonElement("""{"url":"http://localhost:9/x","headers":{"X-Api":"{{key:nas}}"}}"""))
        assertEquals(reply, "key_requires_https", error(reply))
        assertTrue("the proxy never got the request: ${plain.requests}", plain.requests.isEmpty())
    }

    @Test
    fun httpKeyToListedNameResolvingPublicRefused() {
        // A listed name that resolved to a public address (split-horizon DNS away from home, a
        // resolver that answers any name, a public IP he listed): no key over http.
        val listed: (String) -> Boolean = { it == "nas.example.com" }
        val public = InetAddress.getByName("93.184.216.34")
        val private = InetAddress.getByName("192.168.1.5")
        assertFalse(cleartextKeyRouteAllowed("nas.example.com", java.net.Proxy.Type.DIRECT, public, listed))
        assertTrue(cleartextKeyRouteAllowed("nas.example.com", java.net.Proxy.Type.DIRECT, private, listed))
        assertFalse("through a proxy", cleartextKeyRouteAllowed("nas.example.com", java.net.Proxy.Type.HTTP, private, listed))
        assertFalse("through SOCKS", cleartextKeyRouteAllowed("nas.example.com", java.net.Proxy.Type.SOCKS, private, listed))
        assertFalse("no route known", cleartextKeyRouteAllowed("nas.example.com", null, null, listed))
        assertFalse("not listed", cleartextKeyRouteAllowed("other.example.com", java.net.Proxy.Type.DIRECT, private, listed))
    }

    /**
     * Fix round 2, N6: a NAS whose name also answers with a global IPv6 address gets the key over its
     * private address: for a keyed plain-http call the resolver keeps only a listed host's private
     * answers. With no private answer left, the hop is still refused (I1).
     */
    @Test
    fun httpKeyToDualStackNasUsesPrivateAddress() {
        plain.reply { TinyServer.Reply(200, body = "fine") }
        val dialled = CopyOnWriteArrayList<List<InetAddress>>()
        val dualStack = okhttp3.Dns { host ->
            if (host == "localhost") listOf(InetAddress.getByName("2001:db8::5"), InetAddress.getByName("127.0.0.1"))
            else throw java.net.UnknownHostException(host)
        }
        val seam: (OkHttpClient, EgressPolicy) -> OkHttpClient = { client, _ ->
            client.newBuilder().dns(dualStack).eventListener(object : okhttp3.EventListener() {
                override fun dnsEnd(call: okhttp3.Call, domainName: String, inetAddressList: List<InetAddress>) {
                    dialled += inetAddressList
                }
            }).build()
        }
        val reply = webFetchTool(OkHttpClient(), keys = Keys(nasKey), egressGuard = seam, egress = listedLocalhost)
            .run(Json.parseToJsonElement("""{"url":"http://localhost:${plain.port}/x","headers":{"X-Api":"{{key:nas}}"}}"""))
        assertNull(reply, error(reply))
        assertEquals("only the private answer is dialled", listOf(listOf(InetAddress.getByName("127.0.0.1"))), dialled)
        assertEquals("nas_Secret123", plain.requests.single().headers["x-api"])

        // The resolver itself: a listed host keeps its private answers, an unlisted one all of
        // them, and a listed host with no private answer keeps what it has (and I1 refuses it).
        val nas = me.rerere.rikkahub.data.ai.net.EgressPolicy.myServers(
            listOf(MyServerEntry.Name("nas.lan")), interactive = true,
        ).startingAt("nas.lan")
        val answers = okhttp3.Dns { host ->
            when (host) {
                "nas.lan", "other.example" -> listOf(InetAddress.getByName("2001:db8::5"), InetAddress.getByName("192.168.1.5"))
                else -> listOf(InetAddress.getByName("2001:db8::7"))
            }
        }
        val dns = keyedCleartextDns(answers, nas)
        assertEquals(listOf(InetAddress.getByName("192.168.1.5")), dns.lookup("nas.lan"))
        assertEquals(2, dns.lookup("other.example").size)
        val onlyGlobal = keyedCleartextDns(okhttp3.Dns { listOf(InetAddress.getByName("2001:db8::7")) }, nas)
        assertEquals(listOf(InetAddress.getByName("2001:db8::7")), onlyGlobal.lookup("nas.lan"))
    }

    @Test
    fun httpsToHttpRedirectWithKeyRefused() {
        server.reply { TinyServer.Reply(301, mapOf("Location" to "http://localhost:${plain.port}/landing")) }

        val reply = tool(Keys(github)).run(Json.parseToJsonElement("""{"url":"$base/start","headers":{"X-Api":"{{key:github}}"}}"""))

        assertEquals(reply, "key_requires_https", error(reply))
        assertEquals(listOf("/start"), server.requests.map { it.path })
        assertTrue("the same host over http never got the key", plain.requests.isEmpty())
    }

    @Test
    fun sameHostRedirectAllowed() {
        server.reply { req ->
            if (req.path == "/start") TinyServer.Reply(302, mapOf("Location" to "/landing"))
            else TinyServer.Reply(200, body = "landed")
        }

        val reply = tool(Keys(github)).run(Json.parseToJsonElement("""{"url":"$base/start","headers":{"X-Api":"{{key:github}}"}}"""))

        val json = Json.parseToJsonElement(reply).jsonObject
        assertEquals(reply, "200", json["status"]?.jsonPrimitive?.content)
        assertEquals(listOf("/start", "/landing"), server.requests.map { it.path })
        assertEquals("ghp_Secret123", server.requests.last().headers["x-api"])
    }

    @Test
    fun hostHeaderOverrideRefusedWhenKeyed() {
        val keys = Keys(github)

        val override = tool(keys).run(Json.parseToJsonElement("""{"url":"$base/x","headers":{"Host":"api.example.com","X-Api":"{{key:github}}"}}"""))
        val keyedHost = tool(keys).run(Json.parseToJsonElement("""{"url":"$base/x","headers":{"host":"{{key:github}}"}}"""))

        assertEquals(override, "key_placement_refused", error(override))
        assertEquals(keyedHost, "key_placement_refused", error(keyedHost))
        assertTrue("nothing was sent", server.requests.isEmpty())
    }

    @Test
    fun filledValueMaskedInBodyFinalUrlHeadersAllEncodings() {
        val value = "pi:s3cret w/+val=ue"
        val forms = listOf(
            value,
            URLEncoder.encode(value, "UTF-8"),
            "pi%3As3cret%20w%2F%2Bval%3Due",
            Base64.getEncoder().encodeToString(value.toByteArray()),
            Base64.getEncoder().withoutPadding().encodeToString(value.toByteArray()),
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray()),
        )
        server.reply { req ->
            TinyServer.Reply(
                200,
                headers = mapOf("X-Echo" to value, "X-Auth-Echo" to req.headers["authorization"].orEmpty()),
                body = forms.joinToString("\n") + "\n" + req.path,
            )
        }
        val key = HttpKey("nas", value, listOf("localhost"))

        val reply = tool(Keys(key)).run(
            Json.parseToJsonElement(
                """{"url":"$base/api?q={{key:nas}}","headers":{"Authorization":"Basic {{key:nas}}"},"include_headers":true,"max_chars":8000}""",
            ),
        )

        val sent = server.requests.single()
        assertEquals("Basic with a user:pass key sends its base64", "Basic ${forms[3]}", sent.headers["authorization"])
        assertEquals(value, URLDecoder.decode(sent.path.substringAfter("q="), "UTF-8"))
        forms.forEach { form -> assertFalse("'$form' leaked: $reply", reply.contains(form)) }
        assertTrue(reply, reply.contains("{{key:nas}}"))
        val json = Json.parseToJsonElement(reply).jsonObject
        assertTrue(json["final_url"]!!.jsonPrimitive.content.endsWith("q={{key:nas}}"))
    }

    @Test
    fun echoOfTrimmedValueMasked() {
        // A key saved with a stray space before the store trimmed values: OkHttp sends it trimmed.
        server.reply { req -> TinyServer.Reply(200, body = "you sent ${req.headers["x-api"]}") }
        val legacy = HttpKey("stripe", " sk_live_abcdef ", listOf("localhost"))

        val reply = tool(Keys(legacy)).run(Json.parseToJsonElement("""{"url":"$base/whoami","headers":{"X-Api":"{{key:stripe}}"}}"""))

        assertEquals("sk_live_abcdef", server.requests.single().headers["x-api"])
        assertFalse("the trimmed echo leaked: $reply", reply.contains("sk_live_abcdef"))
        assertTrue(reply, reply.contains("you sent {{key:stripe}}"))
    }

    @Test
    fun slashEscapedAndCanonicalUrlEchoesMasked() {
        val value = "wJal/rX+Ut=nF e9"
        server.reply {
            // PHP's json_encode escapes "/", and HttpUrl's own query/path form encodes only the space.
            TinyServer.Reply(200, body = "json: wJal\\/rX+Ut=nF e9\nquery: ?k=wJal/rX+Ut=nF%20e9\npath: /wJal/rX+Ut=nF%20e9")
        }

        val reply = tool(Keys(HttpKey("aws", value, listOf("localhost")))).run(
            Json.parseToJsonElement("""{"url":"$base/x","headers":{"X-Api":"{{key:aws}}"}}"""),
        )

        assertFalse("an echo form leaked: $reply", reply.contains("rX+Ut=nF"))
        assertTrue(reply, reply.contains("query: ?k={{key:aws}}"))
    }

    @Test
    fun basicPasswordHalfEchoMasked() {
        server.reply { TinyServer.Reply(401, body = "bad password 'hunter2pass' for pi") }

        val reply = tool(Keys(HttpKey("nas", "pi:hunter2pass", listOf("localhost")))).run(
            Json.parseToJsonElement("""{"url":"$base/x","headers":{"Authorization":"Basic {{key:nas}}"}}"""),
        )

        assertFalse("the password half leaked: $reply", reply.contains("hunter2pass"))
    }

    @Test
    fun basicShortPasswordHalfNotMaskedEverywhere() {
        // A half shorter than a key may be would be masked wherever those letters appear.
        val secrets = FilledSecrets(mapOf("nas" to "admin:12345"), basicNames = setOf("nas"))

        assertEquals("order 12345 shipped", secrets.mask("order 12345 shipped"))
        assertEquals("the whole value is still masked", "{{key:nas}}", secrets.mask("admin:12345"))
        assertEquals(
            "a long half is still masked",
            "bad {{key:nas}}",
            FilledSecrets(mapOf("nas" to "pi:hunter2pass"), basicNames = setOf("nas")).mask("bad hunter2pass"),
        )
    }

    @Test
    fun byteCapCutLeavesNoValuePrefix() {
        // The raw read stops at 256 KB here; the value straddles that cut, so only its first five
        // characters were read, and a window reaching the end of the read would show them.
        val cap = 256 * 1024
        server.reply { TinyServer.Reply(200, body = "a".repeat(cap - 5) + "ghp_Secret123" + "z".repeat(100)) }

        val reply = tool(Keys(github)).run(
            Json.parseToJsonElement("""{"url":"$base/big","headers":{"X-Api":"{{key:github}}"},"start_index":262000,"max_chars":8192}"""),
        )

        val json = Json.parseToJsonElement(reply).jsonObject
        assertEquals(reply.take(300), "true", json["body_truncated"]?.jsonPrimitive?.content)
        assertFalse("a cut value's prefix leaked", json["body"]!!.jsonPrimitive.content.contains("ghp_S"))
    }

    @Test
    fun rangeHeaderRefusedWhenKeyed() {
        val reply = tool(Keys(github)).run(
            Json.parseToJsonElement("""{"url":"$base/x","headers":{"Range":"bytes=0-3","X-Api":"{{key:github}}"}}"""),
        )

        assertEquals(reply, "key_placement_refused", error(reply))
        assertTrue("a byte range could return the value in pieces no mask matches", server.requests.isEmpty())
    }

    @Test
    fun envelopeFieldNamesNeverMasked() {
        // A key whose value happens to spell one of the envelope's own field names.
        server.reply { TinyServer.Reply(200, body = "fine") }

        val reply = tool(Keys(HttpKey("odd", "final_url", listOf("localhost")))).run(
            Json.parseToJsonElement("""{"url":"$base/x","headers":{"X-Api":"{{key:odd}}"}}"""),
        )

        val json = Json.parseToJsonElement(reply).jsonObject
        assertTrue(reply, json.containsKey("final_url") && json.containsKey("body") && json.containsKey("status"))
    }

    @Test
    fun unopenableKeyAnswersKeyUnavailable() {
        // Listed on the Keys page, but the phone can't open it (Keystore lost, or rebound).
        val listedButSealed = object : HttpKeyLookup {
            override fun list() = listOf(HttpKeyInfo("github", listOf("localhost")))
            override fun get(name: String): HttpKey? = null
        }

        val reply = tool(listedButSealed).run(Json.parseToJsonElement("""{"url":"$base/x","headers":{"X-Api":"{{key:github}}"}}"""))

        assertEquals(reply, "key_unavailable", error(reply))
        assertTrue(reply, reply.contains("re-enter it in Settings › Keys"))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun filledRequestNeverPrintsValues() {
        val filled = fillWebFetchKeys(
            "https://localhost/repos?token={{key:github}}",
            listOf("X-Api" to "{{key:github}}"),
            null,
            Keys(github),
        )

        assertTrue(filled is KeyFill.Filled)
        assertFalse("a log line of the fill would carry the key: $filled", filled.toString().contains("ghp_Secret123"))
    }

    @Test
    fun requestLogMasksTaggedValues() {
        Logging.setRequestLoggingEnabled(true)
        Logging.clear()
        server.reply { TinyServer.Reply(200, headers = mapOf("X-Echo" to "ghp_Secret123"), body = "ok") }
        val logged = LoopbackTls.client().addNetworkInterceptor(RequestLoggingInterceptor()).build()

        tool(Keys(github), logged).run(Json.parseToJsonElement("""{"url":"$base/q?search={{key:github}}","headers":{"X-Custom":"{{key:github}}"}}"""))

        val logs = Logging.getRequestLogs()
        assertEquals(1, logs.size)
        val entry = logs.single()
        assertFalse("request log leaked the key: $entry", entry.toString().contains("ghp_Secret123"))
        assertTrue(entry.url, entry.url.contains("search={{key:github}}"))
        assertEquals("{{key:github}}", entry.requestHeaders["X-Custom"])
    }

    /** The context ChatToolAssembly builds for a conversation marked the way [mark] marks it. */
    private fun contextOf(mark: (Uuid) -> Unit): Pair<Uuid, ToolInvocationContext> {
        val id = Uuid.random()
        mark(id)
        return id to ToolInvocationContext(
            callerConversationId = id.toString(),
            isHeadless = HeadlessConversations.isHeadless(id),
            isOwnerChannel = HeadlessConversations.isOwnerChannel(id),
        )
    }

    @Test
    fun subAgentRunGetsNoKeys() {
        // A sub-agent run, as SubAgentOverlay marks it; cron, workflows and RUN_TASK use mark() too.
        val (id, context) = contextOf { HeadlessConversations.mark(it); HeadlessConversations.markUnattendedOnly(it) }
        try {
            val keys = webFetchKeysFor(context, Keys(github))
            val fetch = webFetchTool(LoopbackTls.client().build(), keys = keys, egressGuard = { guarded, _ -> guarded })

            assertNull(keys)
            assertFalse("no key paragraph", fetch.description.contains("{{key:"))
            val reply = fetch.run(Json.parseToJsonElement("""{"url":"$base/x","headers":{"X-Api":"{{key:github}}"}}"""))
            assertEquals(reply, "unknown_key", error(reply))
            assertTrue(server.requests.isEmpty())
        } finally {
            HeadlessConversations.unmark(id)
        }
    }

    @Test
    fun pinnedExactWebFetchFillsKeysOnlyForThatCall() {
        // A scheduled job he pinned one keyed call on: that call, exactly as pinned, gets the key.
        server.reply { TinyServer.Reply(200, body = "fine") }
        val pinned = """{"url":"$base/me","headers":{"Authorization":"Bearer {{key:github}}"}}"""
        val (id, context) = contextOf {
            HeadlessConversations.mark(it)
            HeadlessConversations.grantTool(it, "web_fetch", pinned, pinned = true)
        }
        try {
            val runContext = context.copy(pinnedCalls = HeadlessConversations.pinnedCalls(id))
            val keys = webFetchKeysFor(runContext, Keys(github))
            val fetch = webFetchTool(
                LoopbackTls.client().build(),
                keys = keys,
                egressGuard = { guarded, _ -> guarded },
                keyedCallAllowed = webFetchKeyedCallGate(runContext),
            )

            val reply = fetch.run(Json.parseToJsonElement(pinned))
            assertEquals(reply, "Bearer ghp_Secret123", server.requests.single().headers["authorization"])

            // The same key in any other call of that run is unknown: only the pin carries it.
            val other = fetch.run(Json.parseToJsonElement("""{"url":"$base/other","headers":{"Authorization":"Bearer {{key:github}}"}}"""))
            assertEquals(other, "unknown_key", error(other))
            assertEquals(1, server.requests.size)

            // A parked run's one-time approval is not a pin: no keys.
            val (resumed, resumedContext) = contextOf {
                HeadlessConversations.mark(it)
                HeadlessConversations.grantTool(it, "web_fetch", pinned)
            }
            try {
                assertNull(webFetchKeysFor(resumedContext.copy(pinnedCalls = HeadlessConversations.pinnedCalls(resumed)), Keys(github)))
            } finally {
                HeadlessConversations.unmark(resumed)
            }
        } finally {
            HeadlessConversations.unmark(id)
        }
    }

    @Test
    fun ownerTelegramRunKeepsKeys() {
        // His own private chat with the bot: headless, but approvals reach him there.
        val (id, context) = contextOf {
            HeadlessConversations.markOwnerChannel(it)
            me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(it)
        }
        try {
            assertTrue(context.isHeadless)
            assertNotNull(webFetchKeysFor(context, Keys(github)))
            assertNotNull(
                "a chat in the app keeps them too",
                webFetchKeysFor(ToolInvocationContext(callerConversationId = Uuid.random().toString()), Keys(github)),
            )
        } finally {
            HeadlessConversations.unmark(id)
        }
        // Fix round 1, m2: another whitelisted chat (a group, a second person) is not his.
        val (group, groupContext) = contextOf { HeadlessConversations.markOwnerChannel(it) }
        try {
            assertNull(webFetchKeysFor(groupContext, Keys(github)))
        } finally {
            HeadlessConversations.unmark(group)
        }
    }

    @Test
    fun descriptionListsKeyNamesAndHostsNeverValues() {
        val description = tool(Keys(github, HttpKey("nas", "pw-value", listOf("*.example.com")))).description

        assertTrue(description, description.contains("{{key:NAME}}"))
        assertTrue(description, description.contains("github") && description.contains("localhost"))
        assertTrue(description, description.contains("nas") && description.contains("*.example.com"))
        assertFalse(description.contains("ghp_Secret123") || description.contains("pw-value"))
        assertFalse("no keys, no key paragraph", webFetchTool(OkHttpClient()).description.contains("{{key:"))
    }

    @Test
    fun approvalSentenceNamesHostAndKey() {
        val args = Json.parseToJsonElement("""{"url":"https://api.x.com/v1/me","headers":{"Authorization":"Bearer {{key:github}}"}}""")

        val sentence = approvalSentence("web_fetch", args)

        assertEquals("GET api.x.com — uses key github", sentence.text)
        assertFalse("the card still shows the whole call", sentence.complete)
        assertEquals("GET api.x.com", approvalSentence("web_fetch", Json.parseToJsonElement("""{"url":"https://api.x.com/a"}""")).text)
    }

    // ---- The card is skipped only for a keyed call the tool refuses before sending anything ----

    private val githubOnly: () -> List<HttpKeyInfo>? = { listOf(HttpKeyInfo("github", listOf("api.github.com"))) }

    @Test
    fun cardSkippedOnlyForUnboundHostOrUnknownName() {
        fun refused(json: String, saved: () -> List<HttpKeyInfo>? = githubOnly, toolName: String = "web_fetch") =
            webFetchKeyCallRefused(toolName, Json.parseToJsonElement(json), saved)
        val unbound = """{"url":"https://api.example.com/x","headers":{"Authorization":"Bearer {{key:github}}"}}"""

        assertTrue("a host the key is not bound to", refused(unbound))
        assertTrue("a name with no saved key", refused("""{"url":"https://api.github.com/user?k={{key:nope}}"}"""))
        assertFalse(
            "its own host asks as usual",
            refused("""{"url":"https://api.github.com/user","headers":{"Authorization":"Bearer {{key:github}}"}}"""),
        )
        assertFalse("no readable store: asks as usual", refused(unbound, saved = { null }))
        assertFalse("another tool is not judged", refused(unbound, toolName = "web_extract"))
        assertFalse(
            "a call with no key never reads the store",
            refused("""{"url":"https://api.example.com/x"}""", saved = { throw AssertionError("the store was read") }),
        )
    }

    @Test
    fun callWhoseCardIsSkippedIsRefusedUnsent() {
        val keys = Keys(HttpKey("github", "ghp_Secret123", listOf("api.github.com")))
        for ((json, expected) in listOf(
            """{"url":"$base/x","headers":{"X-Api":"{{key:github}}"}}""" to "key_host_refused",
            """{"url":"$base/x?k={{key:nope}}"}""" to "unknown_key",
        )) {
            val input = Json.parseToJsonElement(json)
            assertTrue(json, webFetchKeyCallRefused("web_fetch", input) { keys.list() })

            val reply = tool(keys).run(input)

            assertEquals(reply, expected, error(reply))
        }
        assertTrue("nothing was sent", server.requests.isEmpty())
    }

    @Test
    fun refusedBindingNeverOpensTheKey() {
        val opened = mutableListOf<String>()
        val watched = object : HttpKeyLookup {
            override fun list() = listOf(HttpKeyInfo("github", listOf("api.github.com")))
            override fun get(name: String): HttpKey {
                opened += name
                return HttpKey(name, "ghp_Secret123", listOf("api.github.com"))
            }
        }

        val unbound = (fillWebFetchKeys("https://localhost/x?t={{key:github}}", emptyList(), null, watched) as KeyFill.Refused).envelope
        val unknown = fillWebFetchKeys(
            "https://api.github.com/x?t={{key:github}}",
            listOf("X-Other" to "{{key:nope}}"),
            null,
            watched,
        ) as KeyFill.Refused

        assertEquals(unbound, "key_host_refused", error(unbound))
        assertTrue("names the key and the host: $unbound", unbound.contains("'github'") && unbound.contains("not localhost"))
        assertFalse(unbound.contains("ghp_Secret123"))
        assertEquals(unknown.envelope, "unknown_key", error(unknown.envelope))
        assertTrue("no key was opened: $opened", opened.isEmpty())
    }

    @Test
    fun keyedYoutubeUrlRefusedUnsent() {
        // A YouTube page read as text normally goes to its captions; a call naming a key goes
        // through the key fill instead, so a key it may not use stops it before anything is sent.
        val sent = CopyOnWriteArrayList<String>()
        val offline = OkHttpClient.Builder().addInterceptor { chain ->
            sent += chain.request().url.host
            throw IOException("offline in this test")
        }.build()

        val reply = webFetchTool(offline, keys = Keys(github), egressGuard = { guarded, _ -> guarded }).run(
            Json.parseToJsonElement("""{"url":"https://www.youtube.com/watch?v=abcDEF12345&t={{key:nope}}","extract_mode":"article"}"""),
        )

        assertEquals(reply, "unknown_key", error(reply))
        assertTrue("nothing was sent: $sent", sent.isEmpty())
    }

    @Test
    fun skippedCardCallRefusedWhenKeysChangeBeforeItRuns() {
        val proposed = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "web_fetch",
            input = """{"url":"https://api.example.com/x","headers":{"Authorization":"Bearer {{key:github}}"}}""",
        )
        val marked = markedKeyRefusedUnasked(proposed)
        val nowBound: () -> List<HttpKeyInfo>? = { listOf(HttpKeyInfo("github", listOf("api.github.com", "api.example.com"))) }

        assertNull("still refused by the tool: it runs into that refusal", keyRefusedUnaskedRecheck(marked, githubOnly))
        val refused = keyRefusedUnaskedRecheck(marked, nowBound)
        assertNotNull("the keys changed while it waited: refused instead of sent unasked", refused)
        assertEquals(refused, "key_binding_changed", error(refused!!))
        assertNotNull("no readable store: refused too", keyRefusedUnaskedRecheck(marked) { null })
        assertNull("a call whose card was not skipped is left alone", keyRefusedUnaskedRecheck(proposed, nowBound))
    }

    /**
     * A throwaway TLS identity for `localhost` and `127.0.0.1`, made by the JDK's own keytool for
     * this run (no key material is kept in the repo), and a client that trusts only it.
     */
    private object LoopbackTls {
        private const val PASSWORD = "loopback"

        private val keyStore: KeyStore by lazy {
            val dir = Files.createTempDirectory("webfetch-keys-tls")
            val storePath = dir.resolve("loopback.p12")
            val bin = Paths.get(System.getProperty("java.home"), "bin")
            val keytool = listOf("keytool.exe", "keytool").map { bin.resolve(it) }.first { Files.exists(it) }
            val process = ProcessBuilder(
                keytool.toString(), "-genkeypair", "-alias", "loopback", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", storePath.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.use { it.readBytes().decodeToString() }
            check(process.waitFor() == 0) { "keytool failed: $output" }
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(storePath).use { store.load(it, PASSWORD.toCharArray()) }
            Files.deleteIfExists(storePath)
            Files.deleteIfExists(dir)
            store
        }

        val serverContext: SSLContext by lazy {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, PASSWORD.toCharArray())
            SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        }

        private val trustManager: X509TrustManager by lazy {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(keyStore)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        private val clientContext: SSLContext by lazy {
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        }

        fun client(): OkHttpClient.Builder = OkHttpClient.Builder().sslSocketFactory(clientContext.socketFactory, trustManager)
    }

    /** A one-request-per-connection HTTP/1.1 server on 127.0.0.1 (TLS when [tls] is set) that records what it got. */
    private class TinyServer(tls: SSLContext?) : AutoCloseable {
        data class Received(val method: String, val path: String, val headers: Map<String, String>, val body: String)
        data class Reply(val status: Int, val headers: Map<String, String> = emptyMap(), val body: String = "")

        private val socket: ServerSocket = tls?.serverSocketFactory?.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            ?: ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<Received>()
        @Volatile private var handler: (Received) -> Reply = { Reply(200) }

        fun reply(handler: (Received) -> Reply) {
            this.handler = handler
        }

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
                        // A client that hangs up mid-handshake (a refused redirect hop) is not a failure here.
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
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
            }
            val received = Received(method, path, headers, String(body))
            requests += received
            val reply = handler(received)
            val bytes = reply.body.toByteArray()
            val head = buildString {
                append("HTTP/1.1 ${reply.status} X\r\n")
                reply.headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("Content-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
            }
            s.getOutputStream().apply {
                write(head.toByteArray())
                write(bytes)
                flush()
            }
        }

        override fun close() {
            socket.close()
        }
    }
}
