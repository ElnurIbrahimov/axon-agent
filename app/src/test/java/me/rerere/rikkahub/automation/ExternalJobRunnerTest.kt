package me.rerere.rikkahub.automation

import android.app.Application
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.pins.PinKind
import me.rerere.rikkahub.data.pins.PinMac
import me.rerere.rikkahub.data.pins.PinnedGrantRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Tasker's RUN_JOB fires one existing job by id, through the job's own run, pins included. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExternalJobRunnerTest {

    private lateinit var db: AppDatabase
    private lateinit var jobs: ScheduledJobRepository
    private val fired = mutableListOf<String>()

    private val job = ScheduledJobEntity(
        id = "job-1", name = "Summary", prompt = "Summarize my SMS", assistantId = "a",
        scheduleType = "cron", cronExpression = "@daily", createdAtMs = 1L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobs = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private var paused = false
    private val runner get() = ExternalJobRunner(jobs, paused = { paused }) { fired += it }

    @Test
    fun runJobFromTrustedPackageWithoutTokenRefused() {
        // A trusted package passes the general trust gate, but RUN_JOB fires pinned power: it
        // needs his token as well, whoever sends it.
        val trusted = classifyTrust(
            enabled = true,
            callerPackage = "net.dinglisch.android.taskerm",
            trustedPackages = setOf("net.dinglisch.android.taskerm"),
            storedToken = "owner-token-123",
            presentedToken = null,
        )
        assertEquals(ExternalAutomationDispatcher.TrustResult.Trusted, trusted)
        assertEquals(false, runJobTokenPresented(storedToken = "owner-token-123", presentedToken = null))
        assertEquals(false, runJobTokenPresented(storedToken = "owner-token-123", presentedToken = "guess"))
        assertEquals(false, runJobTokenPresented(storedToken = null, presentedToken = ""))
        assertEquals(true, runJobTokenPresented(storedToken = "owner-token-123", presentedToken = "owner-token-123"))
    }

    @Test
    fun runJobRefusedWhilePaused() = runBlocking {
        // He paused automations because a job misbehaves: Tasker can't keep firing it.
        jobs.upsert(job)
        paused = true

        assertEquals("rejected:automations_paused", runner.run("job-1"))
        assertTrue(fired.isEmpty())

        paused = false
        assertEquals("accepted", runner.run("job-1"))
    }

    @Test
    fun runJobByIdUsesPins() = runBlocking {
        jobs.upsert(job)
        val key = KeyGenerator.getInstance("HmacSHA256").generateKey()
        val pins = PinnedGrantRepository(db.pinnedGrantDao(), PinMac { key })
        pins.create(job, PinKind.READ, "list_sms_inbox", null)!!
        pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://status.example.com/health"}""")!!

        // The fire does what CronJobWorker's run does for the fired job: the same grant step
        // (grantJobPins, which runLlm calls; CronApprovalParkingTest pins that wiring).
        val runConv = kotlin.uuid.Uuid.random()
        var sealed = false
        val firing = ExternalJobRunner(jobs, paused = { false }) { id ->
            fired += id
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.mark(runConv)
            sealed = me.rerere.rikkahub.service.grantJobPins(runConv, jobs.getById(id)!!) { pins.validPinsFor(it) }
        }
        try {
            assertEquals("accepted", firing.run("job-1"))

            assertEquals(listOf("job-1"), fired)
            assertTrue("the fired run is sealed", sealed && me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(runConv))
            assertTrue(me.rerere.rikkahub.data.ai.tools.HeadlessConversations.toolNameGranted(runConv, "list_sms_inbox"))
            assertEquals(
                setOf(me.rerere.rikkahub.data.ai.canonicalToolSignature("web_fetch", """{"url":"https://status.example.com/health"}""")),
                me.rerere.rikkahub.data.ai.tools.HeadlessConversations.pinnedCalls(runConv),
            )
        } finally {
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.unmark(runConv)
        }
    }

    @Test
    fun runJobRefusesWhatItCannotFire() = runBlocking {
        jobs.upsert(job.copy(id = "off", enabled = false))
        assertEquals("rejected:missing_job_id", runner.run(" "))
        assertEquals("rejected:job_not_found", runner.run("nope"))
        assertEquals("rejected:job_disabled", runner.run("off"))
        assertTrue(fired.isEmpty())
    }
}
