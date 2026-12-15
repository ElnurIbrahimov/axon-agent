package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import me.rerere.rikkahub.testsupport.LoopbackHttpServer
import java.net.InetAddress
import java.net.UnknownHostException

class DownloadToolTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val resolve: (String) -> List<InetAddress> = { host ->
        mapOf("nas.lan" to "192.168.1.30", "router.lan" to "192.168.1.1", "example.com" to "93.184.216.34")[host]
            ?.let { listOf(InetAddress.getByName(it)) } ?: throw UnknownHostException(host)
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    /** A client that answers every call with [status] and [body], made without a network. */
    private fun answering(status: Int, body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("x")
            .body(body.toResponseBody("text/plain".toMediaType()))
            .build()
    }.build()

    @Test(expected = IllegalStateException::class)
    fun `download_file throws when url is missing`() {
        // Tool calls error("url is required") -> IllegalStateException
        execTool(downloadTool(NULL_CONTEXT), """{}""")
    }

    /** T3: the call hands the download to the background and answers at once, as DownloadManager's did. */
    @Test
    fun `T3, download_file starts the download in the background and answers at once`() {
        val started = mutableListOf<Pair<String, String>>()
        val tool = downloadTool(EgressPolicy.PUBLIC_ONLY, resolve) { url, name -> started += url to name; "work-1" }
        val out = Json.parseToJsonElement(execTool(tool, """{"url":"https://example.com/files/report.pdf"}""")).jsonObject
        assertEquals("download started", out.text("status"))
        assertEquals("report.pdf", out.text("filename"))
        assertEquals("work-1", out.text("download_id"))
        assertEquals("dispatched", out.text("effect"))
        assertEquals(listOf("https://example.com/files/report.pdf" to "report.pdf"), started)
        val refused = execTool(downloadTool(EgressPolicy.PUBLIC_ONLY, resolve) { _, _ -> error("must not start") }, """{"url":"http://10.0.0.1/f.bin"}""")
        assertTrue(refused, refused.contains("blocked_address"))
    }

    /**
     * T3: the file comes through the guarded client (the policy bound to the link's host), which
     * checks every redirect hop and every name it resolves, into a temp file that is then published.
     * DownloadManager used to fetch it after a one-time check of the first host.
     */
    @Test
    fun `T3, a download goes through the guarded client into a temp file, then into Downloads`() = runBlocking {
        val guarded = mutableListOf<EgressPolicy>()
        val tempDir = temp.newFolder("tmp")
        val downloads = temp.newFolder("Download")
        val out = fetchToDownloads(
            url = "https://example.com/files/report.txt",
            name = "report.txt",
            egress = EgressPolicy.PUBLIC_ONLY,
            client = answering(200, "hello"),
            tempDir = tempDir,
            egressGuard = { client, policy -> guarded += policy; client },
            publish = { file, name, mime ->
                val target = File(downloads, name)
                file.copyTo(target)
                assertEquals("text/plain", mime)
                SavedDownload(target.path, target.toURI().toString(), name)
            },
        )
        assertEquals("every download is fetched through the guard", 1, guarded.size)
        assertEquals("downloaded", out.text("status"))
        assertEquals(File(downloads, "report.txt").path, out.text("path"))
        assertEquals(5L, out["bytes"]?.jsonPrimitive?.longOrNull)
        assertEquals("verified", out.text("effect"))
        assertEquals("hello", File(downloads, "report.txt").readBytes().decodeToString())
        assertTrue("the temp file is gone", tempDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `T3, a hop the guard refuses or a failed answer saves nothing`() = runBlocking {
        val tempDir = temp.newFolder("tmp")
        var published = 0
        suspend fun fetch(egressGuard: (OkHttpClient, EgressPolicy) -> OkHttpClient) = fetchToDownloads(
            url = "https://example.com/a.zip",
            name = "a.zip",
            egress = EgressPolicy.PUBLIC_ONLY,
            client = answering(404, "nope"),
            tempDir = tempDir,
            egressGuard = egressGuard,
            publish = { _, name, _ -> published++; SavedDownload(null, "content://x", name) },
        )
        // A redirect to his router, refused by the guard on that hop.
        val blocked = fetch { _, _ ->
            OkHttpClient.Builder().addInterceptor { throw UnknownHostException("blocked_private_address: 10.0.0.1") }.build()
        }
        assertEquals("blocked_address", blocked.text("error"))
        val missing = fetch { client, _ -> client }
        assertEquals("download_failed", missing.text("error"))
        assertEquals("HTTP 404", missing.text("reason"))
        assertEquals("failed", missing.text("effect"))
        assertEquals(0, published)
        assertTrue(tempDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `T3, a body past the limit is not kept`() {
        val target = temp.newFile("part")
        val source = okio.Buffer().writeUtf8("x".repeat(100))
        assertNull(copyWithin(source, target, maxBytes = 10))
        assertEquals(100L, copyWithin(okio.Buffer().writeUtf8("x".repeat(100)), temp.newFile("ok"), maxBytes = 100))
    }

    /**
     * Fix round 1, P-ex1: download_file had no private-address check at all (DownloadManager reached
     * any LAN host or loopback). It now follows web_fetch's policy: a private address only for his
     * listed servers in a run he is present for, never unattended.
     */
    @Test
    fun downloadFileToPrivateAddressRefusedUnlessListedInteractive() {
        val entries = me.rerere.rikkahub.data.ai.net.MyServers.entries(listOf("nas.lan", "192.168.1.20"))
        val present = EgressPolicy.myServers(entries, interactive = true)
        val away = EgressPolicy.myServers(entries, interactive = false)
        val public = EgressPolicy.PUBLIC_ONLY

        assertNull(downloadTargetRefusal("http://nas.lan/backup.tar", present, resolve))
        assertNull(downloadTargetRefusal("http://192.168.1.20/f.bin", present, resolve))
        assertNull("a public file needs nothing", downloadTargetRefusal("https://example.com/report.pdf", public, resolve))
        for ((url, policy) in listOf(
            "http://192.168.1.20/f.bin" to public,
            "http://nas.lan/backup.tar" to away,
            "http://router.lan/config.bin" to present,
            "http://127.0.0.1:8080/x" to present,
            "http://169.254.169.254/latest/meta-data" to present,
            "file:///data/data/x/databases/app.db" to present,
            "not a url" to present,
        )) {
            val refusal = downloadTargetRefusal(url, policy, resolve)
            org.junit.Assert.assertNotNull(url, refusal)
        }
        // The tool refuses before anything is fetched (and the context is touched).
        val reply = execTool(downloadTool(NULL_CONTEXT), """{"url":"http://192.168.1.20/f.bin"}""")
        assertTrue(reply, reply.contains("blocked_address"))
    }

    /** Allows his private addresses only for the name `localhost`: the loopback server's own name, not 127.0.0.1. */
    private val localhostOnly = object : EgressPolicy {
        override fun allowsPrivate(host: String, address: InetAddress?): Boolean = host == "localhost"
    }

    private val resolveLocal: (String) -> List<InetAddress> = { host ->
        if (host == "localhost") listOf(InetAddress.getByName("127.0.0.1")) else resolve(host)
    }

    /**
     * T3 review: the production guard (not a stub) on a real redirect: the first hop is allowed,
     * the 302 into 127.0.0.1 is refused before it is asked, and nothing is saved.
     */
    @Test
    fun `T3 review, a redirect into loopback is refused by the production guard`() = runBlocking {
        LoopbackHttpServer { path, port ->
            when (path) {
                "/ok.txt" -> LoopbackHttpServer.ok("hello")
                else -> LoopbackHttpServer.redirect("http://127.0.0.1:$port/secret")
            }
        }.use { server ->
            var published = 0
            suspend fun fetch(path: String) = fetchToDownloads(
                url = "http://localhost:${server.port}$path",
                name = path.removePrefix("/"),
                egress = localhostOnly,
                client = OkHttpClient(),
                tempDir = temp.root.resolve("tmp"),
                egressGuard = DOWNLOAD_EGRESS_GUARD,
                publish = { _, name, _ -> published++; SavedDownload(null, "content://x", name) },
            )
            assertEquals("the allowed hop goes through", "downloaded", fetch("/ok.txt").text("status"))
            assertEquals("blocked_address", fetch("/a.zip").text("error"))
            assertEquals(1, published)
            assertTrue(server.paths.toString(), server.paths.none { it.startsWith("/secret") })
        }
    }

    private suspend fun prepare(vararg sources: String?, headless: Boolean = false, egress: EgressPolicy = localhostOnly) =
        prepareMediaSources(sources.toList(), headless, egress, OkHttpClient(), resolve = resolveLocal)

    /**
     * T3 review: the player gets a web link's final URL, followed through the production guard: a
     * redirect into loopback is refused on that hop, before it is asked.
     */
    @Test
    fun `T3 review, play_media follows a link through the guard`() = runBlocking {
        LoopbackHttpServer { path, port ->
            when (path) {
                "/song.mp3" -> LoopbackHttpServer.redirect("http://localhost:$port/real.mp3")
                "/real.mp3" -> LoopbackHttpServer.ok("ID3", type = "audio/mpeg")
                else -> LoopbackHttpServer.redirect("http://127.0.0.1:$port/secret")
            }
        }.use { server ->
            val base = "http://localhost:${server.port}"
            assertEquals(listOf("$base/real.mp3", null), prepare("$base/song.mp3", null).resolved)
            assertTrue(prepare("$base/sneaky.mp3").refusal.orEmpty().contains("blocked_address"))
            assertTrue(server.paths.toString(), server.paths.none { it.startsWith("/secret") })
        }
    }

    /** T3 review: play_media plays only a path or a file, content or http(s) uri; rtsp and the rest reach the network past every check. */
    @Test
    fun `T3 review, play_media plays known schemes only`() = runBlocking {
        assertTrue(prepare("rtsp://example.com/live").refusal.orEmpty().contains("unsupported_source"))
        assertTrue(prepare("/sdcard/Music/a.mp3", "RTSP://example.com/art").refusal.orEmpty().contains("unsupported_source"))
        assertEquals(
            listOf("/sdcard/Music/a.mp3", "content://media/external/audio/1"),
            prepare("/sdcard/Music/a.mp3", "content://media/external/audio/1").resolved,
        )
    }

    /** T3 review: a web link in any case gets the private-address check, and none plays in a headless run. */
    @Test
    fun `T3 review, play_media checks a web link in any case`() = runBlocking {
        assertTrue(prepare("HTTP://10.0.0.1/x.mp3").refusal.orEmpty().contains("blocked_address"))
        assertTrue(
            "a private address off his list",
            prepare("http://192.168.1.1/x.mp3", egress = EgressPolicy.PUBLIC_ONLY).refusal.orEmpty().contains("blocked_address"),
        )
        assertTrue(prepare("HTTPS://example.com/a.mp3", headless = true).refusal.orEmpty().contains("unattended"))
    }
}
