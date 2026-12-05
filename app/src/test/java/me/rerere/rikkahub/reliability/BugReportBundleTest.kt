package me.rerere.rikkahub.reliability

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM coverage for the bug-report bundle assembly: the zip writer round-trips entry
 * names/contents, and optional extra entries (doctor.txt from the Doctor screen) run
 * through the same secret redaction as logcat before they are written.
 *
 * The Android-side entry collection (logcat capture, cache-dir paths) is not JVM
 * reachable; the wiring around it is pinned in DoctorBundleWiringTest.
 */
class BugReportBundleTest {

    @Test
    fun `writeZip round-trips entry names and contents`() {
        val target = File.createTempFile("bundle", ".zip")
        try {
            writeZip(
                target,
                listOf(
                    "meta.txt" to "app=test",
                    "doctor.txt" to "[ok] everything fine",
                ),
            )
            ZipFile(target).use { zip ->
                assertEquals(2, zip.size())
                val meta = zip.getEntry("meta.txt")
                val doctor = zip.getEntry("doctor.txt")
                assertTrue(meta != null && doctor != null)
                assertEquals(
                    "app=test",
                    zip.getInputStream(meta).readBytes().decodeToString(),
                )
                assertEquals(
                    "[ok] everything fine",
                    zip.getInputStream(doctor).readBytes().decodeToString(),
                )
            }
        } finally {
            target.delete()
        }
    }

    @Test
    fun `extra entries are redacted before zipping`() {
        // Shaped like a Telegram bot token; SecretRedactor must blank it.
        val token = "123456789:" + "A".repeat(35)
        val redacted = redactEntries(mapOf("doctor.txt" to "telegram token=$token ok"))
        val content = redacted.getValue("doctor.txt")
        assertTrue(content, content.contains("[redacted-telegram-token]"))
        assertFalse(content, content.contains(token))
    }
}
