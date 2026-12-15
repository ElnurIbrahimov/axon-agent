package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

/**
 * T3: download_file hands the download to [DownloadWorker], so the turn goes on at once. The
 * worker is run here by WorkManager's test runtime from the production request: the link is
 * checked again, the file comes through the guarded client into a temp file, then into
 * MediaStore's Downloads, at most the size limit, and a notification says how it ended.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DownloadWorkerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val requests = AtomicInteger()
    private val notices = mutableListOf<String>()
    private lateinit var deps: DownloadWorker.Deps

    private val resolve: (String) -> List<InetAddress> = { host ->
        mapOf("files.example.com" to "93.184.216.34", "nas.lan" to "192.168.1.30")[host]?.let { listOf(InetAddress.getByName(it)) } ?: throw UnknownHostException(host)
    }

    private fun answering(body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        requests.incrementAndGet()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("text/plain".toMediaType())).build()
    }.build()

    private fun deps(
        client: OkHttpClient,
        egressGuard: (OkHttpClient, me.rerere.rikkahub.data.ai.net.EgressPolicy) -> OkHttpClient = { c, _ -> c },
        publish: (File, String, String?) -> SavedDownload = { file, name, mime -> publishToDownloads(context, file, name, mime) },
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
        currentMyServers: List<String> = emptyList(),
    ) = DownloadWorker.Deps(client, temp.root.resolve("tmp"), egressGuard, publish, resolve, { title, text -> notices += "$title|$text" }, maxBytes) {
        currentMyServers
    }

    @Before
    fun setUp() {
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    DownloadWorker(appContext, workerParameters, deps)
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @After
    fun tearDown() {
        WorkManager.getInstance(context).cancelAllWork().result.get()
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    /** Enqueues the production request and waits for WorkManager to finish it. */
    private fun run(url: String, name: String, myServers: List<String> = emptyList()): Pair<WorkInfo, JsonObject> {
        val request = DownloadWorker.request(url, name, myServers)
        val manager = WorkManager.getInstance(context)
        manager.enqueue(request).result.get()
        val deadline = System.currentTimeMillis() + 10_000
        var info = manager.getWorkInfoById(request.id).get()
        while (info?.state?.isFinished != true && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            info = manager.getWorkInfoById(request.id).get()
        }
        val finished = checkNotNull(info) { "no work info" }
        assertTrue("still ${finished.state}", finished.state.isFinished)
        val outcome = Json.parseToJsonElement(finished.outputData.getString(DownloadWorker.KEY_OUTCOME) ?: "{}").jsonObject
        return finished to outcome
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    @Test
    fun `T3, the worker refuses a private address, on the link and on a hop`() {
        deps = deps(answering("router page"))
        val (direct, refused) = run("http://10.0.0.1/config.bin", "config.bin")
        assertEquals(WorkInfo.State.FAILED, direct.state)
        assertEquals("blocked_address", refused.text("error"))
        assertEquals("nothing was fetched", 0, requests.get())

        // A public link whose redirect or second lookup the guarded client refuses.
        deps = deps(answering("x"), egressGuard = { _, _ ->
            OkHttpClient.Builder().addInterceptor { throw UnknownHostException("blocked_private_address: 10.0.0.1") }.build()
        })
        val (_, hop) = run("https://files.example.com/a.zip", "a.zip")
        assertEquals("blocked_address", hop.text("error"))
        assertTrue(notices.last(), notices.last().startsWith("Download failed"))
    }

    @Test
    fun `T3, a finished download lands in MediaStore's Downloads`() {
        val media = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        // The bytes MediaStore is handed for the row the download inserts (the fake's first).
        val written = java.io.ByteArrayOutputStream()
        org.robolectric.Shadows.shadowOf(context.contentResolver)
            .registerOutputStream(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, 1), written)
        deps = deps(answering("hello"))
        val (info, outcome) = run("https://files.example.com/files/report.txt", "report.txt")
        assertEquals(WorkInfo.State.SUCCEEDED, info.state)
        assertEquals("downloaded", outcome.text("status"))
        assertEquals("report.txt", outcome.text("filename"))
        val row = media.rows.values.single()
        assertEquals("report.txt", row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals(0, row.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(android.os.Environment.DIRECTORY_DOWNLOADS, row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH).trimEnd('/'))
        assertEquals("hello", written.toByteArray().decodeToString())
        assertTrue(notices.single(), notices.single().startsWith("Download finished"))
        assertTrue("the temp file is gone", temp.root.resolve("tmp").listFiles().isNullOrEmpty())
    }

    @Test
    fun `T3, a file past the size limit is not kept`() {
        var published = 0
        deps = deps(answering("x".repeat(5_000)), publish = { _, name, _ -> published++; SavedDownload(null, "content://x", name) }, maxBytes = 1_000)
        val (info, outcome) = run("https://files.example.com/big.iso", "big.iso")
        assertEquals(WorkInfo.State.FAILED, info.state)
        assertEquals("download_failed", outcome.text("error"))
        assertTrue(outcome.text("reason").orEmpty(), outcome.text("reason").orEmpty().startsWith("larger than"))
        assertEquals(0, published)
        assertTrue(temp.root.resolve("tmp").listFiles().isNullOrEmpty())
    }

    /** T3 review: a server he removed from My servers after the call is not reached when the work runs. */
    @Test
    fun `T3 review, the worker reaches only servers still on his list`() {
        deps = deps(answering("backup"), publish = { _, name, _ -> SavedDownload(null, "content://x", name) }, currentMyServers = listOf("nas.lan"))
        val (kept, _) = run("http://nas.lan/backup.tar", "backup.tar", myServers = listOf("nas.lan"))
        assertEquals(WorkInfo.State.SUCCEEDED, kept.state)
        deps = deps(answering("backup"), currentMyServers = emptyList())
        val (removed, outcome) = run("http://nas.lan/backup.tar", "backup.tar", myServers = listOf("nas.lan"))
        assertEquals(WorkInfo.State.FAILED, removed.state)
        assertEquals("blocked_address", outcome.text("error"))
    }

    /** T3 review: a failure anywhere in the download or the publish still ends in the failure notice. */
    @Test
    fun `T3 review, a crash while publishing still tells him`() {
        deps = deps(answering("x"), publish = { _, _, _ -> throw IllegalStateException("MediaStore refused") })
        val (info, outcome) = run("https://files.example.com/a.zip", "a.zip")
        assertEquals(WorkInfo.State.FAILED, info.state)
        assertEquals("MediaStore refused", outcome.text("reason"))
        assertTrue(notices.single(), notices.single().startsWith("Download failed"))
    }

    /** T3 review: a temp file a killed run left is swept; one another download is writing now is kept. */
    @Test
    fun `T3 review, stale temp files are swept when a download starts`() {
        val dir = temp.root.resolve("tmp").apply { mkdirs() }
        val stale = dir.resolve("download-1.part").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000) }
        val fresh = dir.resolve("download-2.part").apply { writeText("x") }
        deps = deps(answering("x"), publish = { _, name, _ -> SavedDownload(null, "content://x", name) })
        run("https://files.example.com/a.zip", "a.zip")
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    /** T3 review: work Android keeps stopping and restarting ends after a few tries, with the notice. */
    @Test
    fun `T3 review, a download stopped three times gives up`() = kotlinx.coroutines.runBlocking {
        deps = deps(answering("x"))
        val worker = androidx.work.testing.TestListenableWorkerBuilder<DownloadWorker>(context)
            .setInputData(androidx.work.workDataOf(DownloadWorker.KEY_URL to "https://files.example.com/a.zip", DownloadWorker.KEY_NAME to "a.zip"))
            .setRunAttemptCount(3)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    DownloadWorker(appContext, workerParameters, deps)
            })
            .build()
        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        assertEquals("nothing was fetched", 0, requests.get())
        assertTrue(notices.single(), notices.single().startsWith("Download failed"))
    }

    /** MediaStore as far as a download needs it: insert a row, update it and read its name (the bytes: registerOutputStream). */
    class FakeMediaStore : ContentProvider() {
        val rows = mutableMapOf<Long, ContentValues>()
        private var next = 1L

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = next++
            rows[id] = ContentValues(values)
            return ContentUris.withAppendedId(uri, id)
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = rows[ContentUris.parseId(uri)] ?: return 0
            values?.let(row::putAll)
            return 1
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            val row = rows[ContentUris.parseId(uri)]
            val columns = projection ?: arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
            return MatrixCursor(columns).apply { if (row != null) addRow(columns.map { row.get(it) }) }
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0
    }
}
