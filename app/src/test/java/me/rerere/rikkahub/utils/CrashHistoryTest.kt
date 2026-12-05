package me.rerere.rikkahub.utils

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The crash and freeze history: the last ten, not only the last one; ANRs and kills from the
 * system's exit records; and Safe Mode only for a crash he saw or a crash loop at launch.
 */
class CrashHistoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun crash(at: Long, foreground: Boolean = false, sinceStartMs: Long? = 60_000L) =
        CrashHistory.Entry(at, CrashHistory.KIND_CRASH, foreground, sinceStartMs, "java.lang.IllegalStateException: boom at $at")

    @Test
    fun `keeps the newest ten and drops the rest`() {
        val dir = tmp.newFolder("crash-history")
        (1L..12L).forEach { CrashHistory.record(dir, crash(at = it * 1_000)) }

        val entries = CrashHistory.list(dir)

        assertEquals(CrashHistory.MAX_ENTRIES, entries.size)
        assertEquals(12_000L, entries.first().timestampMs)
        assertEquals(3_000L, entries.last().timestampMs)
        assertEquals(CrashHistory.MAX_ENTRIES, dir.listFiles()!!.size)
        assertTrue(entries.first().text.contains("boom at 12000"))
        assertEquals(60_000L, entries.first().sinceStartMs)
    }

    @Test
    fun `a crash he saw goes to safe mode`() {
        assertTrue(CrashHistory.shouldEnterSafeMode(foreground = true, sinceStartMs = 3_600_000, nowMs = 10_000, previousCrash = null))
    }

    @Test
    fun `one background crash does not`() {
        assertFalse(CrashHistory.shouldEnterSafeMode(foreground = false, sinceStartMs = 3_600_000, nowMs = 10_000, previousCrash = null))
        // Even right after start, a first crash is not yet a loop.
        assertFalse(CrashHistory.shouldEnterSafeMode(foreground = false, sinceStartMs = 2_000, nowMs = 10_000, previousCrash = null))
    }

    @Test
    fun `two launch crashes in a row do`() {
        val now = 1_000_000L
        val earlier = crash(at = now - 60_000, sinceStartMs = 1_500)
        assertTrue(CrashHistory.shouldEnterSafeMode(foreground = false, sinceStartMs = 2_000, nowMs = now, previousCrash = earlier))
        // Not when the earlier one was long ago, or happened deep into a run.
        val longAgo = crash(at = now - CrashHistory.REPEAT_WINDOW_MS - 1, sinceStartMs = 1_500)
        assertFalse(CrashHistory.shouldEnterSafeMode(foreground = false, sinceStartMs = 2_000, nowMs = now, previousCrash = longAgo))
        val lateInRun = crash(at = now - 60_000, sinceStartMs = 3_600_000)
        assertFalse(CrashHistory.shouldEnterSafeMode(foreground = false, sinceStartMs = 2_000, nowMs = now, previousCrash = lateInRun))
    }

    @Test
    fun `an ANR is recorded with the main thread's stack`() {
        val trace = "----- pid 1 at x -----\nCmd line: excp.rikkahub\n\nDALVIK THREADS (2):\n" +
            "\"main\" prio=5 tid=1 Blocked\n  at me.rerere.Slow.work(Slow.kt:10)\n\n" +
            "\"other\" prio=5 tid=2 Native\n  at elsewhere\n"
        val entry = CrashHistory.exitEntry(
            ApplicationExitInfo.REASON_ANR,
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
            timestampMs = 42L,
            description = "Input dispatching timed out",
            trace = trace,
        )

        assertNotNull(entry)
        assertEquals(CrashHistory.KIND_ANR, entry!!.kind)
        assertTrue(entry.foreground)
        assertTrue(entry.text.contains("me.rerere.Slow.work"))
        assertFalse(entry.text.contains("elsewhere"))

        val dir = tmp.newFolder("anr")
        CrashHistory.record(dir, entry)
        assertEquals(CrashHistory.KIND_ANR, CrashHistory.list(dir).single().kind)
    }

    @Test
    fun `a kill of the running service is recorded, routine exits are not`() {
        val service = CrashHistory.exitEntry(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            timestampMs = 7L,
            description = null,
            trace = null,
        )
        assertEquals(CrashHistory.KIND_EXIT, service?.kind)
        assertFalse(service!!.foreground)

        val cached = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        assertNull(CrashHistory.exitEntry(ApplicationExitInfo.REASON_LOW_MEMORY, cached, 7L, null, null))
        assertNull(CrashHistory.exitEntry(ApplicationExitInfo.REASON_USER_REQUESTED, 100, 7L, null, null))
        // Java crashes are written by the crash handler itself.
        assertNull(CrashHistory.exitEntry(ApplicationExitInfo.REASON_CRASH, 100, 7L, null, null))
    }
}
