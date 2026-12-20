package me.rerere.rikkahub.ui.pages.setting.doctor

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.telegram.TelegramPollStallTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * B9 S4 / S5 / S7: the Doctor says what it checked.
 *
 *  - S4: a blocking probe (the integrity PRAGMA, the DNS lookup) gets a real deadline; one still
 *    running then is "not checked" (INFO), one that threw is a WARN, and neither is a corrupt
 *    database or a dead network.
 *  - S5: the Telegram row reads the poll loop's tracker: a silent loop or a 409 is a WARN even
 *    while the service runs.
 *  - S7: Clear cache only touches the caches the app rebuilds, and nothing written in the last
 *    ten minutes.
 *
 * [DoctorChecks] needs a real Context, so, as in the other Doctor tests, the decisions it uses are
 * tested directly.
 */
class DoctorHonestyTest {

    // ----- S4 ---------------------------------------------------------------------------------

    @Test
    fun `a probe that outlives its deadline is reported at the deadline, not when it ends`() = runBlocking {
        val probe = SharedProbe<String?>("test", keepMs = 60_000L)
        val started = System.nanoTime()
        // A call that cannot be cancelled, like the PRAGMA on a big database.
        val result = probe.read(deadlineMs = 100L) {
            Thread.sleep(1_500L)
            "ok"
        }.result
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(ProbeResult.StillRunning, result)
        assertTrue("the Doctor waited $waitedMs ms for a 100 ms deadline", waitedMs < 1_000L)
        probe.runningAnswer()?.await()
        Unit
    }

    @Test
    fun `a probe that answers in time is its answer, and one that throws is a failure`() = runBlocking {
        assertEquals(ProbeResult.Done("ok"), SharedProbe<String?>("test", keepMs = 0L).read(deadlineMs = 2_000L) { "ok" }.result)
        val failed = SharedProbe<String?>("test", keepMs = 0L).read(deadlineMs = 2_000L) { error("database is locked") }.result
        assertTrue(failed is ProbeResult.Failed)
        assertEquals("database is locked", (failed as ProbeResult.Failed).error.message)
    }

    @Test
    fun `opening the Doctor again while a check runs starts no second scan`() = runBlocking {
        val probe = SharedProbe<String?>("test", keepMs = 60_000L)
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val slowScan: suspend () -> String? = {
            scans.incrementAndGet()
            Thread.sleep(600L)
            "ok"
        }

        assertEquals(ProbeResult.StillRunning, probe.read(deadlineMs = 50L, block = slowScan).result)
        assertEquals(ProbeResult.StillRunning, probe.read(deadlineMs = 50L, block = slowScan).result)
        probe.runningAnswer()!!.await()
        val after = probe.read(deadlineMs = 50L, block = slowScan)

        assertEquals("the kept answer", ProbeResult.Done("ok"), after.result)
        assertEquals("one scan for three opens", 1, scans.get())
    }

    @Test
    fun `a slow check that finds corruption shows it, and an old answer is checked again`() = runBlocking {
        var now = 1_000_000L
        val probe = SharedProbe<String?>("test", keepMs = 60_000L, clock = { now })
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val slowCorrupt: suspend () -> String? = {
            scans.incrementAndGet()
            Thread.sleep(300L)
            "row 4 missing from index message_fts"
        }

        assertEquals(ProbeResult.StillRunning, probe.read(deadlineMs = 50L, block = slowCorrupt).result)
        probe.runningAnswer()?.await()
        val shown = probe.read(deadlineMs = 50L, block = slowCorrupt).result
        assertEquals(Severity.FAIL, integritySeverity(shown))

        now += 60_001L
        // The count goes up on the scan's own thread: its answer first, then the count.
        probe.read(deadlineMs = 50L, block = slowCorrupt).pending?.await()
        assertEquals("an answer past its keep time is checked again", 2, scans.get())
        Unit
    }

    @Test
    fun `only a definitive answer is kept, so a check that threw or gave none runs again at the next open`() = runBlocking {
        val probe = SharedProbe<String?>("test", keepMs = 60_000L, definitive = { it != null })
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val locked: suspend () -> String? = { scans.incrementAndGet(); error("database is locked") }
        val none: suspend () -> String? = { scans.incrementAndGet(); null }
        val ok: suspend () -> String? = { scans.incrementAndGet(); "ok" }

        assertTrue(probe.read(deadlineMs = 2_000L, block = locked).result is ProbeResult.Failed)
        assertTrue(probe.read(deadlineMs = 2_000L, block = locked).result is ProbeResult.Failed)
        assertEquals("a database that was locked is checked again", 2, scans.get())
        assertEquals(ProbeResult.Done(null), probe.read(deadlineMs = 2_000L, block = none).result)
        probe.read(deadlineMs = 2_000L, block = none)
        assertEquals("no answer is checked again", 4, scans.get())
        probe.read(deadlineMs = 2_000L, block = ok)
        assertEquals(ProbeResult.Done("ok"), probe.read(deadlineMs = 2_000L, block = ok).result)
        assertEquals("ok is kept", 5, scans.get())
    }

    @Test
    fun `a check that lands while the rest of the run goes on still brings its answer, a failure too`() = runBlocking {
        val now = 1_000_000L
        val probe = SharedProbe<String?>("test", keepMs = 60_000L, clock = { now }, definitive = { it != null })
        val scans = java.util.concurrent.atomic.AtomicInteger()
        val slowLocked: suspend () -> String? = {
            scans.incrementAndGet()
            Thread.sleep(300L)
            error("database is locked")
        }
        val runStartedAt = now

        val first = probe.read(deadlineMs = 50L, block = slowLocked)
        assertEquals(ProbeResult.StillRunning, first.result)
        // It lands while the rest of the Doctor run goes on: no check is running any more when the run ends.
        first.pending!!.await()
        val row = DoctorCheck("db.integrity", DoctorCategory.Database, "Integrity", "Still checking", Severity.INFO, awaits = first.pending)

        assertTrue("the Doctor runs again for it", kotlinx.coroutines.withTimeout(5_000L) { awaitRowAnswers(listOf(row)) })
        val again = probe.read(deadlineMs = 50L, reuseSinceMs = runStartedAt, block = slowLocked)
        assertTrue("its own answer, though a failure is not kept", again.result is ProbeResult.Failed)
        assertEquals("and no second scan", 1, scans.get())
        assertFalse("nothing to wait for without such a row", awaitRowAnswers(listOf(row.copy(awaits = null))))
    }

    @Test
    fun `only an answer other than ok is a corrupt database`() {
        assertEquals(Severity.OK, integritySeverity(ProbeResult.Done("ok")))
        assertEquals(Severity.FAIL, integritySeverity(ProbeResult.Done("row 4 missing from index message_fts")))
        assertEquals("no answer at all is not proof of damage", Severity.WARN, integritySeverity(ProbeResult.Done(null)))
        assertEquals("still running is not checked", Severity.INFO, integritySeverity(ProbeResult.StillRunning))
        assertEquals("a check that threw", Severity.WARN, integritySeverity(ProbeResult.Failed(IllegalStateException("locked"))))
    }

    @Test
    fun `a lookup still running is not checked, one that failed is a warning`() {
        assertEquals(Severity.OK, dnsSeverity(ProbeResult.Done(true)))
        assertEquals(Severity.WARN, dnsSeverity(ProbeResult.Done(false)))
        assertEquals(Severity.WARN, dnsSeverity(ProbeResult.Failed(java.net.UnknownHostException("dns.google"))))
        assertEquals(Severity.INFO, dnsSeverity(ProbeResult.StillRunning))
    }

    // ----- S5 ---------------------------------------------------------------------------------

    private val threshold = TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS

    @Test
    fun `a running bot Telegram has not answered for minutes is a warning`() {
        val verdict = telegramPollVerdict(
            running = true,
            tokenBlank = false,
            answeredSinceStart = true,
            silentMs = threshold + 60_000L,
            conflictsInARow = 0,
        )
        assertEquals(TelegramPollVerdict.SILENT, verdict)
        assertEquals(Severity.WARN, verdict.severity)
    }

    @Test
    fun `a running bot whose updates another poller takes is a warning`() {
        val verdict = telegramPollVerdict(
            running = true,
            tokenBlank = false,
            answeredSinceStart = true,
            silentMs = 5_000L,
            conflictsInARow = 5,
        )
        assertEquals(TelegramPollVerdict.CONFLICT, verdict)
        assertEquals(Severity.WARN, verdict.severity)
        // One 409 is often the old long poll a recycle left behind.
        assertEquals(
            TelegramPollVerdict.ANSWERING,
            telegramPollVerdict(running = true, tokenBlank = false, answeredSinceStart = true, silentMs = 5_000L, conflictsInARow = 1),
        )
    }

    @Test
    fun `the stall checker's restart does not make a silent bot look answered`() {
        val tracker = TelegramPollStallTracker()
        tracker.startRun()
        tracker.markUpdate()
        Thread.sleep(60L)
        // The checker recycled the loop: the stall clock starts over, Telegram has still not answered.
        tracker.resetBaseline()

        val verdict = telegramPollVerdictOf(running = true, tokenBlank = false, tracker = tracker, stallThresholdMs = 40L)

        assertEquals(TelegramPollVerdict.SILENT, verdict)
        assertTrue(tracker.millisSinceLastAnswer() >= 60L)
    }

    @Test
    fun `a bot Telegram answers is OK, and one just started waits as info`() {
        assertEquals(
            TelegramPollVerdict.ANSWERING,
            telegramPollVerdict(running = true, tokenBlank = false, answeredSinceStart = true, silentMs = 10_000L, conflictsInARow = 0),
        )
        val waiting = telegramPollVerdict(running = true, tokenBlank = false, answeredSinceStart = false, silentMs = 20_000L, conflictsInARow = 0)
        assertEquals(TelegramPollVerdict.WAITING_FIRST_ANSWER, waiting)
        assertEquals(Severity.INFO, waiting.severity)
    }

    @Test
    fun `a stopped bot is a failure unless the token row already says why`() {
        assertEquals(
            Severity.FAIL,
            telegramPollVerdict(running = false, tokenBlank = false, answeredSinceStart = false, silentMs = 0L, conflictsInARow = 0).severity,
        )
        assertEquals(
            Severity.INFO,
            telegramPollVerdict(running = false, tokenBlank = true, answeredSinceStart = false, silentMs = 0L, conflictsInARow = 0).severity,
        )
    }

    @Test
    fun `the tracker tells a 409 from an answer, and a new start from both`() {
        val tracker = TelegramPollStallTracker()
        tracker.startRun()
        assertFalse(tracker.answeredSinceStart)
        assertEquals("a start is not an answer", 0L, tracker.successCount)
        tracker.markConflict()
        tracker.markConflict()
        assertEquals(2, tracker.conflictsInARow)
        assertTrue(tracker.answeredSinceStart)
        assertFalse("a 409 is still Telegram answering", tracker.isStalled(thresholdMs = 60_000L))
        tracker.markUpdate()
        assertEquals("the stream came back", 0, tracker.conflictsInARow)
        tracker.markConflict()
        tracker.startRun()
        assertEquals(0, tracker.conflictsInARow)
        assertFalse(tracker.answeredSinceStart)
    }

    // ----- S7 ---------------------------------------------------------------------------------

    private lateinit var cacheDir: File
    private val now = 1_800_000_000_000L
    private val old = now - CACHE_CLEAR_MIN_AGE_MS - 60_000L

    @Before fun setUp() {
        cacheDir = Files.createTempDirectory("doctor-cache-test").toFile()
    }

    @After fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun file(path: String, bytes: Int, modified: Long): File =
        File(cacheDir, path).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(bytes))
            setLastModified(modified)
        }

    @Test
    fun `clear cache leaves a backup being staged, a restore download and a recording alone`() {
        val image = file("image_cache/abc.0", 100, old)
        val docText = file("doc_text/k.txt", 50, old)
        val staging = file("backup-123/settings.json", 10, old)
        val archive = file("backup_2026_1.zip", 10, old)
        val restore = file("restore-1.zip", 10, old)
        val recording = file("recordings/rec.m4a", 10, old)
        val share = file("share-staging/a.pdf", 10, old)
        val telegramShot = file("telegram-screen-1.jpg", 20, old)
        val cameraShot = file("camera_1.jpg", 10, old)

        assertEquals("what the row says can be cleared", 170L, disposableCacheFiles(cacheDir, nowMs = now).sumOf { it.length() })
        val freed = clearDisposableCache(cacheDir, nowMs = now)

        assertEquals(170L, freed)
        assertFalse(image.exists())
        assertFalse(docText.exists())
        assertFalse("a screenshot already sent to Telegram", telegramShot.exists())
        listOf(staging, archive, restore, recording, share, cameraShot).forEach {
            assertTrue("${it.name} is work in progress, not cache", it.exists())
        }
    }

    @Test
    fun `clear cache skips anything written in the last ten minutes`() {
        val fresh = file("image_cache/new.0", 100, now - 60_000L)
        val stale = file("image_cache/old.0", 100, old)
        val freshShot = file("screenshots/screen-1.jpg", 100, now - 5 * 60_000L)

        val freed = clearDisposableCache(cacheDir, nowMs = now)

        assertEquals(100L, freed)
        assertTrue(fresh.exists())
        assertTrue(freshShot.exists())
        assertFalse(stale.exists())
        assertTrue("the entry folder itself stays", File(cacheDir, "image_cache").isDirectory)
    }
}
