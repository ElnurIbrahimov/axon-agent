package me.rerere.rikkahub.data.ai.tools.local

import android.app.DownloadManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadToolTest {

    // The enqueue and the DownloadManager query need a device; what the tool reports from what
    // the query saw is the pure downloadOutcome below.

    @Test(expected = IllegalStateException::class)
    fun `download_file throws when url is missing`() {
        // Tool calls error("url is required") -> IllegalStateException
        val tool = downloadTool(NULL_CONTEXT)
        execTool(tool, """{}""")
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    @Test
    fun `the description says a download saved to a content location answers with its uri`() {
        val description = downloadTool(NULL_CONTEXT).description
        org.junit.Assert.assertTrue(description, "uri" in description && "content://" in description)
    }

    @Test
    fun `a finished download reports the file it really wrote`() {
        // The tool used to answer "success" at enqueue with the name it asked for; Android saves
        // report-1.pdf when report.pdf exists, and a 404 still said success.
        val out = downloadOutcome(
            42L,
            "report.pdf",
            DownloadSnapshot(DownloadManager.STATUS_SUCCESSFUL, 0, "file:///storage/emulated/0/Download/report-1.pdf", 2_048, 2_048),
        )
        assertEquals("/storage/emulated/0/Download/report-1.pdf", out.text("path"))
        assertEquals("report-1.pdf", out.text("filename"))
        assertEquals("report.pdf", out.text("requested_filename"))
        assertEquals("verified", out.text("effect"))
        assertEquals(true, out["success"]?.jsonPrimitive?.booleanOrNull)

        val spaced = downloadOutcome(
            43L,
            "my report.pdf",
            DownloadSnapshot(DownloadManager.STATUS_SUCCESSFUL, 0, "file:///storage/emulated/0/Download/my%20report.pdf", 10, 10),
        )
        assertEquals("/storage/emulated/0/Download/my report.pdf", spaced.text("path"))
        assertNull("the name it asked for is not repeated", spaced.text("requested_filename"))
    }

    @Test
    fun `a finished download that is not a file path is not called verified`() {
        // A content:// location used to come back as a made-up "path" and VERIFIED.
        val out = downloadOutcome(
            44L,
            "photo.jpg",
            DownloadSnapshot(DownloadManager.STATUS_SUCCESSFUL, 0, "content://downloads/my_downloads/44", 10, 10),
        )
        assertNull(out.text("path"))
        assertEquals("content://downloads/my_downloads/44", out.text("uri"))
        assertEquals("photo.jpg", out.text("filename"))
        assertEquals("dispatched", out.text("effect"))
    }

    @Test
    fun `a failed download says why`() {
        val notFound = downloadOutcome(7L, "a.zip", DownloadSnapshot(DownloadManager.STATUS_FAILED, 404, null, 0, -1))
        assertEquals("download_failed", notFound.text("error"))
        assertEquals("HTTP 404", notFound.text("reason"))
        // A failure the platform reported is an observed one (the ToolEffect contract).
        assertEquals("failed", notFound.text("effect"))
        assertEquals(false, notFound["success"]?.jsonPrimitive?.booleanOrNull)
        val full = downloadOutcome(
            7L,
            "a.zip",
            DownloadSnapshot(DownloadManager.STATUS_FAILED, DownloadManager.ERROR_INSUFFICIENT_SPACE, null, 0, -1),
        )
        assertEquals("not enough space", full.text("reason"))
        val other = downloadOutcome(
            7L,
            "a.zip",
            DownloadSnapshot(DownloadManager.STATUS_FAILED, DownloadManager.ERROR_FILE_ERROR, null, 0, -1),
        )
        assertEquals("code ${DownloadManager.ERROR_FILE_ERROR}", other.text("reason"))
    }

    @Test
    fun `a download still running says so with the bytes so far`() {
        val out = downloadOutcome(9L, "big.iso", DownloadSnapshot(DownloadManager.STATUS_RUNNING, 0, null, 1_000_000, 5_000_000))
        assertEquals("still downloading", out.text("status"))
        assertEquals(1_000_000L, out["bytes_so_far"]?.jsonPrimitive?.longOrNull)
        assertEquals(5_000_000L, out["total_bytes"]?.jsonPrimitive?.longOrNull)
        assertEquals("dispatched", out.text("effect"))
        assertNull(out.text("path"))

        val unread = downloadOutcome(9L, "big.iso", null)
        assertEquals("dispatched", unread.text("effect"))
        assertEquals("big.iso", unread.text("filename"))
    }

    /**
     * Fix round 1, P-ex1: download_file had no private-address check at all (DownloadManager reached
     * any LAN host or loopback). It now follows web_fetch's policy: a private address only for his
     * listed servers in a run he is present for, never unattended.
     */
    @Test
    fun downloadFileToPrivateAddressRefusedUnlessListedInteractive() {
        val resolve: (String) -> List<java.net.InetAddress> = { host ->
            mapOf("nas.lan" to "192.168.1.30", "router.lan" to "192.168.1.1", "example.com" to "93.184.216.34")[host]
                ?.let { listOf(java.net.InetAddress.getByName(it)) } ?: throw java.net.UnknownHostException(host)
        }
        val entries = me.rerere.rikkahub.data.ai.net.MyServers.entries(listOf("nas.lan", "192.168.1.20"))
        val present = me.rerere.rikkahub.data.ai.net.EgressPolicy.myServers(entries, interactive = true)
        val away = me.rerere.rikkahub.data.ai.net.EgressPolicy.myServers(entries, interactive = false)
        val public = me.rerere.rikkahub.data.ai.net.EgressPolicy.PUBLIC_ONLY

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
        // The tool refuses before DownloadManager (and the context) is touched.
        val reply = execTool(downloadTool(NULL_CONTEXT), """{"url":"http://192.168.1.20/f.bin"}""")
        org.junit.Assert.assertTrue(reply, reply.contains("blocked_address"))
    }
}
