package me.rerere.rikkahub.videogen

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.ai.media.MediaExport
import me.rerere.rikkahub.data.ai.tools.local.toStatusJson
import me.rerere.rikkahub.data.ai.tools.local.videoGenerationStatusTool
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.service.ChatNotificationActionReceiver
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.videogen.provider.VideoGenerationManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A video is paid for when it is submitted, so the app may lose it only when the provider says so.
 * It used to end a job after some failed polls (offline, an outage, a slow queue), when the key was
 * out, when the chosen model had changed, and to forget the finished video's link when its download
 * failed; a failed job was never asked about again. The real repository, worker, database and work
 * queue run here; the vendor is an OkHttp interceptor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VideoNeverGivenUpTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val hour = 60L * 60 * 1000
    private val requests = CopyOnWriteArrayList<Request>()

    /** What the internet answers; a test sets it. */
    @Volatile private var internet: (Request) -> Response = { error("unexpected request ${it.url}") }

    /** Room left on the phone; a test fills it up. */
    @Volatile private var freeBytes = Long.MAX_VALUE

    private lateinit var db: AppDatabase
    private lateinit var prefs: VideoGenPreferences
    private lateinit var files: FilesManager
    private lateinit var repository: VideoGenRepository
    private val scope = AppScope()

    // FileProvider's root check assumes '/' separators, so on a Windows JVM a stand-in builds the uri.
    private val realUri = MediaExport.contentUri

    @Before
    fun setUp() {
        MediaExport.contentUri = { context, file ->
            android.net.Uri.parse("content://${context.packageName}.fileprovider/upload/${file.name}")
        }
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(app)
        TestWorkManager.park = false
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        var held: Preferences = emptyPreferences()
        prefs = VideoGenPreferences(
            app,
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow { emit(held) }
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    transform(held).also { held = it }
            },
        )
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            internet(chain.request())
        }.build()
        files = FilesManager(app, FilesRepository(db.managedFileDao()), scope)
        repository = VideoGenRepository(
            context = app,
            dao = db.videoGenTaskDao(),
            manager = VideoGenerationManager(http),
            prefs = prefs,
            filesManager = files,
            genMediaRepository = GenMediaRepository(db.genMediaDao()),
            okHttpClient = http,
            freeBytes = { freeBytes },
        )
        startKoin { modules(module { single { repository } }) }
        runBlocking { prefs.setApiKey(VideoGenProvider.RUNWAY, "k") }
    }

    @After
    fun tearDown() {
        MediaExport.contentUri = realUri
        stopKoin()
        TestWorkManager.shutdown(app)
        db.close()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    // ---- the vendor

    private fun answer(request: Request, code: Int, body: ResponseBody): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("answer $code").body(body).build()

    private fun json(request: Request, body: String, code: Int = 200) = answer(request, code, body.toResponseBody("application/json".toMediaType()))

    private val stillRunning: (Request) -> Response = { json(it, """{"id":"vendor-1","status":"RUNNING"}""") }

    /** The vendor has the video; the file itself comes from [file]. */
    private fun finished(file: (Request) -> Response): (Request) -> Response = { request ->
        if (request.url.toString() == LINK) file(request) else json(request, """{"id":"vendor-1","status":"SUCCEEDED","output":["$LINK"]}""")
    }

    private val theFile: (Request) -> Response = { answer(it, 200, ByteArray(200_000) { 7 }.toResponseBody("video/mp4".toMediaType())) }

    // ---- the job

    private fun job(
        ageMs: Long,
        status: String = VideoGenTaskEntity.STATUS_RUNNING,
        error: String? = null,
        provider: VideoGenProvider = VideoGenProvider.RUNWAY,
        modelId: String = "gen4.5",
        outputUrl: String? = null,
    ): String {
        val now = System.currentTimeMillis()
        val row = VideoGenTaskEntity(
            id = "task-1", provider = provider.storageKey, taskId = "vendor-1", modelId = modelId, prompt = "a fox in the snow",
            paramsJson = "{}", status = status, error = error, outputUrl = outputUrl, createdAt = now - ageMs, updatedAt = now - ageMs,
        )
        runBlocking { db.videoGenTaskDao().insert(row) }
        return row.id
    }

    private fun row(id: String): VideoGenTaskEntity = runBlocking { repository.get(id) }!!

    private fun waiting(id: String): WorkInfo? =
        TestWorkManager.infos(app, VideoGenPollWorker.workName(id)).singleOrNull { it.state == WorkInfo.State.ENQUEUED }

    /** Runs one poll with [attempt] behind it, through the real worker. */
    private fun poll(id: String, attempt: Int = 0) = runWorker(
        androidx.work.workDataOf(VideoGenPollWorker.KEY_TASK_ID to id, VideoGenPollWorker.KEY_ATTEMPT to attempt),
    )

    /** Runs the poll that waits in the work queue, with the input it was queued with, once it is due and the phone online. */
    private fun runWaitingPoll(id: String) {
        val next = checkNotNull(waiting(id)) { "no poll waits for $id" }
        val before = TestWorkManager.started.size
        val driver = TestWorkManager.driver(app)
        driver.setAllConstraintsMet(next.id)
        if (next.initialDelayMillis > 0) driver.setInitialDelayMet(next.id)
        awaitThat("the waiting poll starts") { TestWorkManager.started.size > before && waiting(id) == null }
        runWorker(TestWorkManager.started.last())
    }

    private fun runWorker(input: androidx.work.Data) {
        val worker = TestListenableWorkerBuilder<VideoGenPollWorker>(app).setInputData(input).build()
        val result = runBlocking { worker.doWork() }
        assertTrue("a poll never asks for WorkManager's growing retry delay: $result", result is ListenableWorker.Result.Success)
    }

    private val notifications get() = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun notice(): Notification? = shadowOf(notifications).allNotifications.singleOrNull()

    /** He swiped the notice away (or tapped it, which clears it too). */
    private fun dismiss() = notifications.cancelAll()

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.words() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private fun videosOnDisk(): List<File> = files.getVideosDir().listFiles().orEmpty().toList()
    private fun gallery(): List<GenMediaEntity> = runBlocking { db.genMediaDao().getAllMedia() }

    // ---- nothing but the provider ends a job before a day

    @Test
    fun `offline and vendor errors never end a job before a day has passed`() {
        val id = job(ageMs = 23 * hour)
        val failures: List<Pair<String, (Request) -> Response>> = listOf(
            "offline" to { throw IOException("Unable to resolve host") },
            "an outage" to { json(it, """{"error":"down"}""", code = 500) },
            "overloaded" to { json(it, "{}", code = 503) },
            "too many requests" to { json(it, "{}", code = 429) },
            "a refused key" to { json(it, "{}", code = 401) },
            "not JSON" to { answer(it, 200, "<html>".toResponseBody("text/html".toMediaType())) },
        )
        for ((what, internetNow) in failures) {
            internet = internetNow
            // Far past the 50 polls that used to be the end of it.
            poll(id, attempt = 500)

            assertEquals(what, VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
            assertEquals("$what: asked again at the slow pace", VIDEO_SLOW_POLL_SECONDS * 1000, waiting(id)?.initialDelayMillis)
        }
        assertNull("he is told nothing went wrong", notice())
    }

    @Test
    fun `a day without a video gives the job up, says so, and offers to check again`() {
        val id = job(ageMs = 24 * hour)
        internet = stillRunning
        poll(id, attempt = 120)

        assertEquals(VideoGenTaskEntity.STATUS_FAILED, row(id).status)
        assertEquals(VIDEO_NO_ANSWER, row(id).error)
        assertNull("no more polls", waiting(id))
        val notice = notice()!!
        assertEquals(VIDEO_NO_ANSWER, notice.words())
        assertEquals(listOf("Check again"), notice.actions.map { it.title.toString() })
        assertTrue("sealed against changes", shadowOf(notice.actions.single().actionIntent).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals("no link is known: a tap opens the app", RouteActivity::class.java.name, tapOf(notice).component!!.className)
        assertTrue("and is not told twice", row(id).notified)
    }

    @Test
    fun `a poll waits for the network and spends nothing while the phone is offline`() {
        val id = job(ageMs = 0)
        VideoGenPollWorker.enqueue(app, id)
        assertEquals(NetworkType.CONNECTED, waiting(id)!!.constraints.requiredNetworkType)
        assertEquals("nothing was asked", 0, requests.size)

        internet = stillRunning
        runWaitingPoll(id)

        assertEquals("then every 45 s", VIDEO_FAST_POLL_SECONDS * 1000, waiting(id)!!.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, waiting(id)!!.constraints.requiredNetworkType)
        runWaitingPoll(id)
        assertEquals("the count goes on from poll to poll", 1, TestWorkManager.started.last().getInt(VideoGenPollWorker.KEY_ATTEMPT, -1))
    }

    @Test
    fun `the provider's own refusal still ends the job at once, with nothing to check again`() {
        val id = job(ageMs = hour)
        internet = { json(it, """{"id":"vendor-1","status":"FAILED","failure":"the prompt was refused"}""") }
        poll(id)

        assertEquals("the prompt was refused", row(id).error)
        assertNull(waiting(id))
        assertNull("no Check again", notice()!!.actions)
        assertFalse(runBlocking { repository.checkAgain(id) })
        assertEquals(VideoGenTaskEntity.STATUS_FAILED, row(id).status)
    }

    // ---- a finished video is not lost to its download

    @Test
    fun `a finished video whose download fails keeps its link and stays open, then arrives`() {
        val id = job(ageMs = hour)
        internet = finished { answer(it, 503, "busy".toResponseBody()) }
        poll(id, attempt = 60)

        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertEquals("the link is kept", LINK, row(id).outputUrl)
        assertNotNull("and it is asked again", waiting(id))

        internet = finished(theFile)
        runWaitingPoll(id)

        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
        assertEquals(200_000L, File(row(id).localPath!!).length())
        assertEquals(LINK, row(id).outputUrl)
        assertEquals("once in the gallery", 1, gallery().size)
        assertEquals("Video ready", notice()!!.title())
    }

    @Test
    fun `a download that breaks halfway leaves no partial file`() {
        val id = job(ageMs = hour)
        internet = finished { request ->
            val chunks = AtomicInteger()
            answer(request, 200, body { sink ->
                if (chunks.incrementAndGet() > 3) throw IOException("connection reset")
                sink.write(ByteArray(8_192) { 1 })
                8_192
            })
        }
        poll(id)

        assertEquals(emptyList<File>(), videosOnDisk())
        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertEquals(LINK, row(id).outputUrl)
    }

    @Test
    fun `given up with the link known, a tap on the notice opens the provider's video`() {
        val id = job(ageMs = 25 * hour)
        internet = finished { answer(it, 500, "no".toResponseBody()) }
        poll(id, attempt = 120)

        assertEquals(VIDEO_NO_ANSWER, row(id).error)
        val notice = notice()!!
        val tap = tapOf(notice)
        assertEquals(Intent.ACTION_VIEW, tap.action)
        assertEquals(LINK, tap.dataString)
        assertEquals("The provider made your video, but it could not be saved on this phone. Tap to open it.", notice.words())
        assertEquals(listOf("Check again"), notice.actions.map { it.title.toString() })
    }

    @Test
    fun `a link that is not https is never opened from the notice`() {
        val id = job(ageMs = 48 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = VIDEO_NO_ANSWER, outputUrl = "intent://evil#Intent;end")
        assertTrue(VideoGenNotifier.notify(app, row(id)))
        assertEquals(RouteActivity::class.java.name, tapOf(notice()!!).component!!.className)
    }

    // ---- finished at the provider, not saved here: he hears of it at once

    private val brokenLink: (Request) -> Response = { answer(it, 503, "busy".toResponseBody()) }
    private val brokenOff: (Request) -> Response = { throw IOException("connection reset") }

    private fun notSaved(reason: String) = "Your video is ready, but it could not be saved here: $reason. Tap to open it."

    @Test
    fun `a finished video that cannot be saved is announced at the first failed try, with its link`() {
        val id = job(ageMs = hour / 12)
        internet = stillRunning
        poll(id)
        assertEquals("Generating video...", notice()!!.title())

        internet = finished(brokenLink)
        poll(id, attempt = 1)

        val notice = notice()!!
        assertEquals("Video ready, but not saved", notice.title())
        assertEquals(notSaved("the provider's link did not give the file"), notice.words())
        assertEquals(Intent.ACTION_VIEW, tapOf(notice).action)
        assertEquals(LINK, tapOf(notice).dataString)
        assertNull("the app keeps trying by itself", notice.actions)
        assertEquals("the job is still open", VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertEquals("and tried again without hurry", VIDEO_SLOW_POLL_SECONDS * 1000, waiting(id)!!.initialDelayMillis)
    }

    @Test
    fun `each reason is told once, and Generating video never comes back after it`() {
        val id = job(ageMs = hour)
        internet = finished(brokenLink)
        poll(id)
        assertNotNull(notice())

        dismiss()
        poll(id, attempt = 51)
        assertNull("the same reason again", notice())

        internet = finished(brokenOff)
        poll(id, attempt = 52)
        assertEquals("a new reason", notSaved("the download broke off"), notice()!!.words())

        dismiss()
        internet = finished(brokenLink)
        poll(id, attempt = 53)
        assertNull("the first reason, told before", notice())
        // A provider that forgets the job after a day answers like one still at work.
        internet = stillRunning
        poll(id, attempt = 54)
        assertNull("not Generating video...", notice())
    }

    @Test
    fun `Video ready replaces the notice once a later try saves the file`() {
        val id = job(ageMs = hour)
        internet = finished(brokenLink)
        poll(id)
        assertEquals("Video ready, but not saved", notice()!!.title())

        internet = finished(theFile)
        runWaitingPoll(id)
        assertEquals("Video ready", notice()!!.title())
        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
        assertNull("nothing is wrong with it any more", row(id).error)
        assertTrue(row(id).notified)
    }

    @Test
    fun `he is told again when the app stops trying after a day, with Check again`() {
        val id = job(ageMs = 23 * hour)
        internet = finished(brokenLink)
        poll(id)
        assertTrue("told why it is not here", row(id).notified)
        dismiss()

        // Two hours later the day is over.
        runBlocking { db.videoGenTaskDao().update(row(id).let { it.copy(createdAt = it.createdAt - 2 * hour) }) }
        poll(id, attempt = 60)
        assertEquals(VIDEO_NO_ANSWER, row(id).error)
        assertEquals(listOf("Check again"), notice()!!.actions.map { it.title.toString() })
        assertEquals(LINK, tapOf(notice()!!).dataString)
    }

    @Test
    fun `a full phone is told so before anything is downloaded`() {
        val id = job(ageMs = hour)
        val read = AtomicInteger()
        freeBytes = 1_000_000
        internet = finished { request ->
            answer(request, 200, body(declared = 50_000_000) {
                read.incrementAndGet()
                -1
            })
        }
        poll(id)

        assertEquals(notSaved("there is not enough free space on the phone"), notice()!!.words())
        assertEquals("no mobile data spent on it", 0, read.get())
        assertEquals(emptyList<File>(), videosOnDisk())
    }

    @Test
    fun `what went wrong is said in plain words`() {
        val cases: List<Pair<String, (Request) -> Response>> = listOf(
            "the file is larger than 256 MB" to { answer(it, 200, body(declared = 300L * 1024 * 1024) { -1 }) },
            "the download took too long" to { throw InterruptedIOException("timeout") },
            "there is not enough free space on the phone" to { throw IOException("write failed: ENOSPC (No space left on device)") },
            "the provider's link did not give the file" to { answer(it, 200, ByteArray(0).toResponseBody("video/mp4".toMediaType())) },
        )
        for ((reason, file) in cases) {
            val id = job(ageMs = hour)
            internet = finished(file)
            poll(id)
            assertEquals(notSaved(reason), notice()!!.words())
            dismiss()
            runBlocking { db.videoGenTaskDao().delete(id) }
        }
    }

    @Test
    fun `with notifications off nothing counts as told, so he hears once they are on`() {
        val id = job(ageMs = hour)
        internet = finished(brokenLink)
        shadowOf(notifications).setNotificationsEnabled(false)
        poll(id)
        assertNull(notice())
        assertFalse(row(id).notified)

        shadowOf(notifications).setNotificationsEnabled(true)
        poll(id, attempt = 51)
        assertEquals("Video ready, but not saved", notice()!!.title())
    }

    @Test
    fun `Check again on a video that is made does not say Generating video`() {
        val id = job(ageMs = 30 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = VIDEO_NO_ANSWER, outputUrl = LINK)
        assertTrue(VideoGenNotifier.notify(app, row(id)))
        assertTrue(runBlocking { repository.checkAgain(id) })
        assertEquals("Video ready, but not saved", notice()!!.title())

        internet = finished(brokenLink)
        runWaitingPoll(id)
        assertEquals("he asked, so he hears why", notSaved("the provider's link did not give the file"), notice()!!.words())
        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
    }

    @Test
    fun `the status tool says a made video is made, with its link`() {
        val id = job(ageMs = hour)
        internet = finished(brokenLink)
        poll(id)
        val open = row(id).toStatusJson()
        assertEquals("finished at the provider, not saved yet", open.text("status"))
        assertEquals("the provider's link did not give the file", open.text("not_saved_because"))
        assertEquals(LINK, open.text("output_url"))
        assertFalse("nothing that reads as a failure: $open", "error" in open)

        runBlocking { repository.giveUp(id) }
        val givenUp = row(id).toStatusJson()
        assertEquals("finished at the provider, not saved yet", givenUp.text("status"))
        assertEquals(LINK, givenUp.text("output_url"))
        assertFalse("it does not deny the video: $givenUp", givenUp.toString().contains("No finished video"))
        assertEquals("true", givenUp.text("can_check_again"))
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.content

    // ---- his settings change while a job runs

    @Test
    fun `a job made with one model is asked about with that model after he picks another`() {
        runBlocking { prefs.setApiKey(VideoGenProvider.FAL, "k") }
        val id = job(ageMs = hour, provider = VideoGenProvider.FAL, modelId = "fal-ai/kling-video/v3/pro/text-to-video")
        runBlocking { prefs.setModel(VideoGenProvider.FAL, "acme/other-model/text-to-video") }
        internet = { json(it, """{"status":"IN_PROGRESS"}""") }
        poll(id)

        assertEquals("https://queue.fal.run/fal-ai/kling-video/requests/vendor-1/status", requests.single().url.toString())
    }

    @Test
    fun `a key taken out does not end the job, and one put back brings the video`() {
        val id = job(ageMs = hour)
        runBlocking { prefs.setApiKey(VideoGenProvider.RUNWAY, "") }
        poll(id, attempt = 60)
        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertEquals(0, requests.size)

        runBlocking { prefs.setApiKey(VideoGenProvider.RUNWAY, "k") }
        internet = finished(theFile)
        runWaitingPoll(id)
        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
    }

    // ---- the start-up sweep

    @Test
    fun `the start-up sweep asks about a three-day-old unfinished job once instead of failing it`() {
        val id = job(ageMs = 72 * hour)
        runBlocking { repository.resumeSweep() }
        assertEquals("the sweep itself ends nothing", VideoGenTaskEntity.STATUS_RUNNING, row(id).status)

        internet = stillRunning
        runWaitingPoll(id)
        assertEquals(1, requests.size)
        assertEquals("only then is it given up", VIDEO_NO_ANSWER, row(id).error)
        assertNull(waiting(id))
    }

    @Test
    fun `a three-day-old job whose video is ready is delivered by the sweep`() {
        val id = job(ageMs = 72 * hour)
        runBlocking { repository.resumeSweep() }
        internet = finished(theFile)
        runWaitingPoll(id)
        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
        assertEquals(1, videosOnDisk().size)
    }

    @Test
    fun `the sweep leaves a poll that already waits, so a restart does not start the quick polls over`() {
        val id = job(ageMs = 5 * hour)
        internet = stillRunning
        poll(id, attempt = 60)
        val before = waiting(id)!!

        runBlocking { repository.resumeSweep() }

        assertEquals("the same poll", before.id, waiting(id)!!.id)
        assertEquals(VIDEO_SLOW_POLL_SECONDS * 1000, waiting(id)!!.initialDelayMillis)
    }

    // ---- "Check again"

    @Test
    fun `Check again on the notice reopens a given-up job and delivers it`() {
        val id = job(ageMs = 24 * hour)
        internet = stillRunning
        poll(id, attempt = 120)
        assertEquals(VIDEO_NO_ANSWER, row(id).error)

        // The button's own intent, delivered to the receiver it names.
        val button = shadowOf(notice()!!.actions.single().actionIntent).savedIntent
        assertEquals(ChatNotificationActionReceiver::class.java.name, button.component!!.className)
        app.registerReceiver(
            ChatNotificationActionReceiver(),
            IntentFilter(ChatNotificationActionReceiver.ACTION_VIDEO_CHECK_AGAIN),
            Context.RECEIVER_NOT_EXPORTED,
        )
        app.sendBroadcast(Intent(button).setComponent(null).setPackage(app.packageName))
        awaitThat("the job is open again") { row(id).status == VideoGenTaskEntity.STATUS_RUNNING && waiting(id) != null }
        assertNull(row(id).error)
        awaitThat("the notice says it is being asked about") { notice()?.title() == "Generating video..." }

        internet = finished(theFile)
        runWaitingPoll(id)
        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
        assertEquals("the owner hears of it", "Video ready", notice()!!.title())
        assertTrue(row(id).notified)
    }

    @Test
    fun `a job checked again is asked about for another day, at the slow pace`() {
        val id = job(ageMs = 30 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = VIDEO_NO_ANSWER)
        assertTrue(runBlocking { repository.checkAgain(id) })
        assertFalse("a second tap finds it open", runBlocking { repository.checkAgain(id) })
        assertEquals("asked at once", 0L, waiting(id)!!.initialDelayMillis)

        // The provider is busy at that very moment: that is no reason to give up again.
        internet = { json(it, "{}", code = 503) }
        runWaitingPoll(id)
        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertEquals(VIDEO_SLOW_POLL_SECONDS * 1000, waiting(id)!!.initialDelayMillis)

        internet = stillRunning
        runWaitingPoll(id)
        assertEquals("the new day travels from poll to poll", VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
        assertNotNull(waiting(id))
    }

    @Test
    fun `videos an older version gave up can be checked again too, a provider's refusal cannot`() {
        for (old in listOf(
            "Timed out waiting for the provider",
            "No result after 24 h - the provider task expired",
            "API key for Runway is no longer configured",
        )) {
            val id = job(ageMs = 90 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = old)
            assertTrue(old, runBlocking { repository.checkAgain(id) })
            runBlocking { db.videoGenTaskDao().delete(id) }
        }
        for ((status, error) in listOf(
            VideoGenTaskEntity.STATUS_FAILED to "Your prompt was flagged",
            VideoGenTaskEntity.STATUS_FAILED to null,
            VideoGenTaskEntity.STATUS_SUCCEEDED to null,
            VideoGenTaskEntity.STATUS_RUNNING to null,
        )) {
            val id = job(ageMs = 90 * hour, status = status, error = error)
            assertFalse("$status $error", runBlocking { repository.checkAgain(id) })
            assertEquals(status, row(id).status)
            assertEquals(error, row(id).error)
            runBlocking { db.videoGenTaskDao().delete(id) }
        }
        assertFalse("a job that is gone", runBlocking { repository.checkAgain("nobody") })
    }

    @Test
    fun `the assistant can check again from chat`() {
        val tool = videoGenerationStatusTool(repository)
        fun call(vararg pairs: Pair<String, JsonPrimitive>): String = runBlocking {
            tool.execute(JsonObject(pairs.toMap()))
        }.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val id = job(ageMs = 30 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = VIDEO_NO_ANSWER)

        assertTrue(call().contains("\"can_check_again\":true"))
        val asked = call("task_id" to JsonPrimitive(id), "check_again" to JsonPrimitive(true))
        assertTrue(asked, asked.contains("\"status\":\"running\"") && !asked.contains("can_check_again"))
        assertNotNull(waiting(id))
        assertTrue(call("task_id" to JsonPrimitive(id), "check_again" to JsonPrimitive(true)).contains("nothing_to_check"))
        assertTrue(call("check_again" to JsonPrimitive(true)).contains("missing_task_id"))
        assertTrue(call("task_id" to JsonPrimitive("nobody"), "check_again" to JsonPrimitive(true)).contains("not_found"))
        // Without the flag it only reads.
        runBlocking { db.videoGenTaskDao().giveUp(id, VIDEO_NO_ANSWER, 1L) }
        call("task_id" to JsonPrimitive(id))
        assertEquals(VideoGenTaskEntity.STATUS_FAILED, row(id).status)
    }

    // ---- the real queue

    @Test
    fun `the real worker puts its next poll in its own place, again and again, until the video is here`() {
        // WorkManager on its own threads with the real worker in it: a poll that queues the next one
        // under its own name cancels itself while it runs, and the next one must survive that.
        TestWorkManager.shutdown(app)
        val realWorkers = Configuration.Builder().setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                VideoGenPollWorker(appContext, workerParameters)
        }).build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, realWorkers, WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS)
        fun makeDue(poll: WorkInfo) {
            val driver = TestWorkManager.driver(app)
            driver.setAllConstraintsMet(poll.id)
            if (poll.initialDelayMillis > 0) driver.setInitialDelayMet(poll.id)
        }

        val id = job(ageMs = 0)
        internet = stillRunning
        VideoGenPollWorker.enqueue(app, id)
        repeat(3) { done ->
            awaitThat("poll ${done + 1} waits") { waiting(id) != null }
            val due = waiting(id)!!
            makeDue(due)
            awaitThat("poll ${done + 1} asks the provider") { requests.size == done + 1 }
            awaitThat("and queues the next one") { waiting(id).let { it != null && it.id != due.id } }
            assertEquals(VIDEO_FAST_POLL_SECONDS * 1000, waiting(id)!!.initialDelayMillis)
        }

        internet = finished(theFile)
        makeDue(waiting(id)!!)
        awaitThat("the video arrives") { row(id).status == VideoGenTaskEntity.STATUS_SUCCEEDED && row(id).notified }
        awaitThat("and nothing is queued any more") { TestWorkManager.infos(app, VideoGenPollWorker.workName(id)).all { it.state.isFinished } }
        assertEquals("three polls, then the last one and its file", 5, requests.size)
        assertEquals(1, videosOnDisk().size)
    }

    // ---- two things at once

    @Test
    fun `two polls of one job at once download and save the video once`() {
        val id = job(ageMs = hour)
        val downloads = AtomicInteger()
        internet = finished { request ->
            downloads.incrementAndGet()
            Thread.sleep(150)
            theFile(request)
        }
        val outcomes = runBlocking {
            List(2) { async(Dispatchers.IO) { repository.poll(id) } }.awaitAll()
        }

        assertEquals(2, outcomes.count { it is PollOutcome.Terminal })
        assertEquals(1, downloads.get())
        assertEquals(1, videosOnDisk().size)
        assertEquals(1, gallery().size)
    }

    @Test
    fun `a poll stopped while it downloads ends there and leaves no file`() {
        val id = job(ageMs = hour)
        val started = CompletableDeferred<Unit>()
        val chunks = AtomicInteger()
        internet = finished { request ->
            answer(request, 200, body { sink ->
                if (chunks.incrementAndGet() > MANY_CHUNKS) return@body -1
                started.complete(Unit)
                Thread.sleep(10)
                sink.write(ByteArray(8_192) { 1 })
                8_192
            })
        }
        runBlocking {
            val poll = launch(Dispatchers.IO) { repository.poll(id) }
            started.await()
            poll.cancelAndJoin()
        }

        assertTrue("it stopped after ${chunks.get()} chunks", chunks.get() < MANY_CHUNKS)
        assertEquals(emptyList<File>(), videosOnDisk())
        assertEquals("the job is still open, for the next poll", VideoGenTaskEntity.STATUS_RUNNING, row(id).status)
    }

    @Test
    fun `a late give-up or notice mark never touches a job that has moved on`() {
        val id = job(ageMs = 30 * hour, status = VideoGenTaskEntity.STATUS_SUCCEEDED)
        runBlocking { repository.giveUp(id) }
        assertEquals(VideoGenTaskEntity.STATUS_SUCCEEDED, row(id).status)
        runBlocking { db.videoGenTaskDao().delete(id) }

        // "Check again" came between the notice and its mark: the reopened job still owes its next notice.
        val reopened = job(ageMs = 30 * hour, status = VideoGenTaskEntity.STATUS_FAILED, error = VIDEO_NO_ANSWER)
        runBlocking {
            repository.checkAgain(reopened)
            repository.markNotified(reopened)
        }
        assertFalse(row(reopened).notified)
    }

    private fun tapOf(notice: Notification): Intent = shadowOf(notice.contentIntent).savedIntent

    /** A body whose bytes come from [next] (bytes written, or -1 at the end), with no declared length unless given. */
    private fun body(declared: Long = -1L, next: (Buffer) -> Long): ResponseBody = object : Source {
        override fun read(sink: Buffer, byteCount: Long): Long = next(sink)
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }.buffer().asResponseBody("video/mp4".toMediaType(), declared)

    private fun awaitThat(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "never happened: $what" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private companion object {
        const val LINK = "https://videos.example.com/fox.mp4"
        const val MANY_CHUNKS = 500
    }
}
