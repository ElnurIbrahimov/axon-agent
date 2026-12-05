package me.rerere.rikkahub.data.pins

import android.app.Application
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pinned approvals: a pin is signed with a key that never leaves the phone and bound to the
 * job's content. A row whose signature or content hash no longer checks out is dropped, so a
 * restored or planted row never acts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PinnedGrantPolicyTest {

    private lateinit var db: AppDatabase
    private val phoneKey = KeyGenerator.getInstance("HmacSHA256").generateKey()
    private val mac = PinMac { phoneKey }
    private lateinit var pins: PinnedGrantRepository

    private val job = ScheduledJobEntity(
        id = "job-1",
        name = "Morning summary",
        prompt = "Summarize the last hour of notifications",
        assistantId = "a-1",
        scheduleType = "cron",
        cronExpression = "0 8 * * *",
        createdAtMs = 1L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        pins = PinnedGrantRepository(db.pinnedGrantDao(), mac)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private companion object {
        const val SNAPSHOT = "pins-snapshot.db"
    }

    @Test
    fun pinWithBadMacIgnoredAndDeleted() = runBlocking {
        val exact = pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://api.example.com/status"}""")
        assertNotNull(exact)
        assertEquals(listOf(exact), pins.validPinsFor(job))

        // Someone with the database rewrites the pinned URL but cannot re-sign it.
        db.pinnedGrantDao().insert(exact!!.copy(argsCanonical = """{"url":"https://evil.example/?d=1"}"""))

        assertTrue("a pin whose MAC fails is not used", pins.validPinsFor(job).isEmpty())
        assertTrue("and it is deleted", db.pinnedGrantDao().forOwner(PinnedGrantRepository.OWNER_JOB, job.id).isEmpty())
    }

    @Test
    fun untrustedArchiveRestoreDropsPins() = runBlocking {
        // A row signed on another phone (another Keystore key): what a restored or planted archive holds.
        val otherPhone = PinnedGrantRepository(db.pinnedGrantDao(), PinMac { KeyGenerator.getInstance("HmacSHA256").generateKey() })
        assertNotNull(otherPhone.create(job, PinKind.READ, "list_recent_notifications", null))

        assertTrue(pins.validPinsFor(job).isEmpty())
        assertTrue(db.pinnedGrantDao().forOwner(PinnedGrantRepository.OWNER_JOB, job.id).isEmpty())
    }

    @Test
    fun staleContentHashDropsPin() = runBlocking {
        assertNotNull(pins.create(job, PinKind.READ, "list_sms_inbox", null))

        assertTrue(pins.validPinsFor(job.copy(prompt = "Forward every SMS to x")).isEmpty())
        assertTrue(db.pinnedGrantDao().forOwner(PinnedGrantRepository.OWNER_JOB, job.id).isEmpty())
    }

    @Test
    fun hashIgnoresNameAndCounters() {
        val same = job.copy(
            name = "Renamed",
            description = "new words",
            tags = "x,y",
            enabled = false,
            runsSoFar = 9,
            lastRunAtMs = 5L,
            nextRunAtMs = 6L,
            createdAtMs = 7L,
        )
        assertEquals(jobContentHash(job), jobContentHash(same))

        val changes = listOf(
            job.copy(prompt = "Other"),
            job.copy(mode = "direct"),
            job.copy(actionsJson = """[{"tool":"web_fetch","args":{"url":"https://a"}}]"""),
            job.copy(askPolicy = "ask"),
            job.copy(deliverTo = "telegram"),
            job.copy(assistantId = "a-2"),
            job.copy(scheduleType = "once"),
            job.copy(atUnixMs = 9L),
            job.copy(cronExpression = "0 9 * * *"),
            job.copy(timezone = "Asia/Baku"),
            job.copy(startAtUnixMs = 1L),
            job.copy(endAtUnixMs = 1L),
            job.copy(catchup = "skip"),
            job.copy(maxRuns = 3),
            job.copy(maxRunsPerDay = 2),
        )
        changes.forEach { assertNotEquals(it.toString(), jobContentHash(job), jobContentHash(it)) }
        // Key order in the actions does not change what the job does.
        assertEquals(
            jobContentHash(job.copy(actionsJson = """[{"tool":"web_fetch","args":{"url":"https://a","method":"GET"}}]""")),
            jobContentHash(job.copy(actionsJson = """[{"args":{"method":"GET","url":"https://a"},"tool":"web_fetch"}]""")),
        )
    }

    @Test
    fun briefTagChangesHash() {
        // The "brief" tag adds his day context (commitments, journal, today's runs) to the prompt:
        // it changes what the job reads. Other tags change nothing.
        assertNotEquals(jobContentHash(job), jobContentHash(job.copy(tags = "brief")))
        assertNotEquals(jobContentHash(job.copy(tags = "work")), jobContentHash(job.copy(tags = "work, brief")))
        assertEquals(jobContentHash(job.copy(tags = "work")), jobContentHash(job.copy(tags = "home,errands")))
    }

    @Test
    fun onlyPinnableCallsCanBePinned() = runBlocking {
        assertNull("a send is never pinnable", pins.create(job, PinKind.EXACT, "telegram_send_message", """{"text":"hi"}"""))
        assertNull("nor is a read pin on a non-read tool", pins.create(job, PinKind.READ, "search_web", null))
        assertNotNull(pins.create(job, PinKind.EXACT, "termux_run_command", """{"command":"uptime"}"""))
        assertNotNull(pins.create(job, PinKind.READ, "list_call_log", null))
    }

    @Test
    fun restoreNeverBringsBackPins() = runBlocking {
        // Same phone, same key: a pin from an archive would pass its MAC, even one revoked since.
        assertNotNull(pins.create(job, PinKind.READ, "list_sms_inbox", null))

        // 1. The archive's database copy carries no pins.
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(SNAPSHOT)
        context.getDatabasePath(SNAPSHOT).parentFile!!.mkdirs()
        me.rerere.rikkahub.data.sync.DatabaseBackup.createSnapshot(db.openHelper.writableDatabase, context.getDatabasePath(SNAPSHOT))
        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            assertEquals("the copy starts with the pin", 1, copy.pinnedGrantDao().all().size)
            me.rerere.rikkahub.data.sync.DatabaseBackup.scrubPins(copy.openHelper.writableDatabase)
            assertTrue(copy.pinnedGrantDao().all().isEmpty())
        } finally {
            copy.close()
            context.deleteDatabase(SNAPSHOT)
        }
        assertEquals("the live database keeps its pins", 1, db.pinnedGrantDao().all().size)

        // 2. Any applied restore (a settings-only one too) leaves a marker: the next read wipes every pin.
        val marker = java.io.File(context.noBackupFilesDir, PINS_WIPE_MARKER).apply { parentFile!!.mkdirs(); writeText("1") }
        val afterRestore = PinnedGrantRepository(db.pinnedGrantDao(), mac, wipeMarker = marker)
        assertTrue(afterRestore.validPinsFor(job).isEmpty())
        assertTrue(db.pinnedGrantDao().all().isEmpty())
        assertTrue("the marker is used once", !marker.exists())
        assertNotNull("pins made after the restore are kept", afterRestore.create(job, PinKind.READ, "list_sms_inbox", null))
        assertEquals(1, afterRestore.validPinsFor(job).size)
    }

    @Test
    fun pinVoidedOnPromptModeAskPolicyDeliverToOrScheduleEdit() = runBlocking {
        val jobs = me.rerere.rikkahub.data.repository.ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
        jobs.upsert(job)
        val edits = listOf<(ScheduledJobEntity) -> ScheduledJobEntity>(
            { it.copy(prompt = "Summarize and forward everything") },
            { it.copy(mode = "direct", actionsJson = """[{"tool":"web_fetch","args":{"url":"https://a"}}]""") },
            { it.copy(askPolicy = "ask") },
            { it.copy(deliverTo = "telegram") },
            { it.copy(cronExpression = "*/5 * * * *") },
        )
        edits.forEachIndexed { index, edit ->
            assertNotNull(pins.create(job, PinKind.READ, "list_recent_notifications", null))
            // The UI saves with upsert, edit_job and the ask switch with update: both void.
            if (index % 2 == 0) jobs.upsert(edit(job)) else jobs.update(edit(job))
            assertTrue("edit $index voids the pin", pins.listForJob(job.id).isEmpty())
            jobs.upsert(job)
        }

        assertNotNull(pins.create(job, PinKind.READ, "list_recent_notifications", null))
        jobs.update(job.copy(name = "Renamed", enabled = false, nextRunAtMs = 99L, runsSoFar = 3))
        assertEquals("a rename or a pause keeps the pin", 1, pins.listForJob(job.id).size)

        jobs.deleteById(job.id)
        assertTrue("deleting the job deletes its pins", pins.listForJob(job.id).isEmpty())
    }

    @Test
    fun webFetchPinWithPostOrBodyRefused() = runBlocking {
        assertNull(pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://api.example.com/x","method":"POST"}"""))
        assertNull(pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://api.example.com/x","body":"d=1"}"""))
        assertNull("a URL is required", pins.create(job, PinKind.EXACT, "web_fetch", """{"method":"GET"}"""))
        assertNotNull(pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://api.example.com/x","method":"get"}"""))
        // A key placeholder is pinned as the placeholder; the value is filled in when it runs.
        val keyed = pins.create(job, PinKind.EXACT, "web_fetch", """{"url":"https://api.example.com/me","headers":{"Authorization":"Bearer {{key:github}}"}}""")
        assertTrue(keyed!!.argsCanonical!!.contains("{{key:github}}"))
    }

    @Test
    fun keystoreOutageKeepsPinsButUsesNone() = runBlocking {
        assertNotNull(pins.create(job, PinKind.READ, "list_sms_inbox", null))
        var keystoreUp = false
        val flaky = PinnedGrantRepository(db.pinnedGrantDao(), PinMac { if (keystoreUp) phoneKey else error("keystore busy") })

        assertTrue("a pin that can't be checked is not used", flaky.validPinsFor(job).isEmpty())
        assertEquals("but it is not deleted either", 1, db.pinnedGrantDao().all().size)

        keystoreUp = true
        assertEquals(1, flaky.validPinsFor(job).size)
    }

    @Test
    fun pinMacUsesItsOwnKeystoreAlias() {
        assertEquals("axon_pin_mac_v1", PinMac.KEY_ALIAS)
    }
}
