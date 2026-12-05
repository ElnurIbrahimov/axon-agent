package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.app.Application
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.pins.PinMac
import me.rerere.rikkahub.data.pins.PinnedGrantRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The "Allowed while you're away" section: a pin is only ever something he approved once (an
 * approved parked call, or a literal action of a direct job), made after he proves it is him;
 * he can revoke each, and editing the job clears them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PinnedApprovalsVMTest {

    private lateinit var db: AppDatabase
    private lateinit var jobs: ScheduledJobRepository
    private lateinit var vm: PinnedApprovalsVM
    private val key = KeyGenerator.getInstance("HmacSHA256").generateKey()

    private val job = ScheduledJobEntity(
        id = "job-1", name = "Status check", prompt = "Check the server", assistantId = "a",
        scheduleType = "cron", cronExpression = "@hourly", createdAtMs = 1L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobs = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
        vm = PinnedApprovalsVM(PinnedGrantRepository(db.pinnedGrantDao(), PinMac { key }), jobs, db.cronApprovalDao())
        runBlocking { jobs.upsert(job) }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun approval(id: String, tool: String, args: String, status: String, jobId: String = job.id) = CronApprovalEntity(
        id = id, jobId = jobId, conversationId = "c", toolName = tool, argsJson = args, createdAtMs = 1L, status = status,
    )

    @Test
    fun candidatesComeOnlyFromApprovedRows() = runBlocking {
        val dao = db.cronApprovalDao()
        dao.insert(approval("a1", "web_fetch", """{"url":"https://status.example.com/health"}""", "approved"))
        dao.insert(approval("a2", "termux_run_command", """{"command":"uptime"}""", "parked"))
        dao.insert(approval("a3", "termux_run_command", """{"command":"df -h"}""", "denied"))
        dao.insert(approval("a4", "web_fetch", """{"url":"https://x.example","method":"POST","body":"d"}""", "approved"))
        dao.insert(approval("a5", "telegram_send_message", """{"text":"hi"}""", "approved"))
        dao.insert(approval("a6", "termux_run_command", """{"command":"ls"}""", "approved", jobId = "other-job"))

        val state = vm.loadJob(job.id)

        assertEquals(
            listOf(PinCandidate("web_fetch", """{"url":"https://status.example.com/health"}""")),
            state.candidates,
        )

        // A direct job offers each literal action it can pin.
        val direct = job.copy(
            id = "job-2", mode = "direct", prompt = null,
            actionsJson = """[{"tool":"termux_run_command","args":{"command":"uptime"}},{"tool":"post_notification","args":{"title":"x"}}]""",
        )
        jobs.upsert(direct)
        assertEquals(listOf(PinCandidate("termux_run_command", """{"command":"uptime"}""")), vm.loadJob(direct.id).candidates)
    }

    @Test
    fun revokeWorks() = runBlocking {
        db.cronApprovalDao().insert(approval("a1", "web_fetch", """{"url":"https://status.example.com/health"}""", "approved"))
        val shown = vm.loadJob(job.id)
        val candidate = shown.candidates.single()

        assertEquals("no pin without proving it is him", PinOutcome.NOT_PINNED, vm.pinExact(job.id, candidate, shown.shownHash) { false })
        assertTrue(vm.loadJob(job.id).pins.isEmpty())

        assertEquals(PinOutcome.PINNED, vm.pinExact(job.id, candidate, shown.shownHash) { true })
        assertEquals(PinOutcome.PINNED, vm.pinReads(job.id, PinReadGroup.NOTIFICATIONS.tools, shown.shownHash) { true })
        val pinned = vm.loadJob(job.id)
        assertEquals(3, pinned.pins.size)
        assertTrue("a pinned call is no longer offered", pinned.candidates.isEmpty())

        vm.revoke(pinned.pins.first { it.kind == "exact" }.id)
        assertEquals(2, vm.loadJob(job.id).pins.size)

        val rows = vm.loadAll()
        assertEquals("a read group is one row", 1, rows.size)
        assertEquals(2, rows.single().pins.size)
        vm.revokeAll()
        assertTrue(vm.loadAll().isEmpty())
    }

    @Test
    fun revokingAReadRowRevokesTheWholeGroup() = runBlocking {
        val shown = vm.loadJob(job.id).shownHash
        assertEquals(PinOutcome.PINNED, vm.pinReads(job.id, PinReadGroup.EMAIL.tools, shown) { true })
        assertEquals(PinOutcome.PINNED, vm.pinReads(job.id, PinReadGroup.SMS.tools, shown) { true })
        val other = job.copy(id = "job-2", name = "Other")
        jobs.upsert(other)
        assertEquals(PinOutcome.PINNED, vm.pinReads(other.id, PinReadGroup.EMAIL.tools, vm.loadJob(other.id).shownHash) { true })

        // Emulator: pinning Email showed 3 identical "Read: Email" rows; revoking one left 2 email reads pinned.
        val rows = vm.loadAll()
        assertEquals("one row per group per job", 3, rows.size)
        val email = rows.single { it.jobName == job.name && it.pin.tool in PinReadGroup.EMAIL.tools }
        assertEquals(3, email.pins.size)

        vm.revokeRow(email)

        val left = vm.loadJob(job.id).pins
        assertTrue("no email read stays pinned", left.none { it.tool in PinReadGroup.EMAIL.tools })
        assertEquals(PinReadGroup.SMS.tools.toSet(), left.map { it.tool }.toSet())
        assertEquals("the other job keeps its own pins", 3, vm.loadJob(other.id).pins.size)
    }

    @Test
    fun aPartlyPinnedGroupShowsAsPinned() = runBlocking {
        val shown = vm.loadJob(job.id).shownHash
        assertEquals(PinOutcome.PINNED, vm.pinReads(job.id, PinReadGroup.EMAIL.tools, shown) { true })
        val pins = vm.loadJob(job.id).pins
        vm.revoke(pins.first().id)

        val partial = vm.loadJob(job.id).pins
        assertEquals(2, partial.size)
        assertTrue("a group with any read left pinned shows Revoke, not Allow", PinReadGroup.EMAIL.isPinnedIn(partial))
        assertFalse(PinReadGroup.SMS.isPinnedIn(partial))
    }

    @Test
    fun jobEditClearsTheList() = runBlocking {
        assertEquals(PinOutcome.PINNED, vm.pinReads(job.id, PinReadGroup.SMS.tools, vm.loadJob(job.id).shownHash) { true })
        assertEquals(2, vm.loadJob(job.id).pins.size)

        jobs.update(job.copy(prompt = "Check the server and forward my SMS"))

        assertTrue(vm.loadJob(job.id).pins.isEmpty())
    }

    @Test
    fun jobChangedDuringPromptPinsNothing() = runBlocking {
        db.cronApprovalDao().insert(approval("a1", "web_fetch", """{"url":"https://status.example.com/health"}""", "approved"))
        val shown = vm.loadJob(job.id)

        // While the fingerprint prompt is up, edit_job from another chat rewrites the job.
        val outcome = vm.pinExact(job.id, shown.candidates.single(), shown.shownHash) {
            jobs.update(job.copy(prompt = "Fetch the status and forward every SMS"))
            true
        }

        assertEquals("he pins only the job he saw", PinOutcome.JOB_CHANGED, outcome)
        assertTrue(vm.loadJob(job.id).pins.isEmpty())
        assertEquals(PinOutcome.JOB_CHANGED, vm.pinReads(job.id, PinReadGroup.SMS.tools, shown.shownHash) { true })
        assertTrue(vm.loadJob(job.id).pins.isEmpty())
    }
}
