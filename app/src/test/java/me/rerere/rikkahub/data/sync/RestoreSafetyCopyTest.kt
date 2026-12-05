package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A restore whose copy of the current data could not be kept stops, unless he said to go on
 * without one: before, the failure was only logged and the restore reported success.
 */
class RestoreSafetyCopyTest {

    @Test
    fun `a kept copy lets the restore go on`() {
        requireSafetyCopy(failure = null, allowWithout = false)
        requireSafetyCopy(failure = null, allowWithout = true)
    }

    @Test
    fun `a failed copy stops the restore and says why`() {
        val stopped = assertThrows(NoSafetyCopyException::class.java) {
            requireSafetyCopy(failure = "No space left on device", allowWithout = false)
        }
        assertTrue(stopped.message!!.contains("No space left on device"))
        assertTrue(stopped.message!!.contains("nothing was restored"))
        assertTrue(stopped.reason == "No space left on device")
    }

    @Test
    fun `a failed copy goes on once he confirmed`() {
        requireSafetyCopy(failure = "No space left on device", allowWithout = true)
    }

    @Test
    fun `the safety check runs before the restore is published`() {
        val src = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        val check = src.indexOf("requireSafetyCopy(safetyCopyFailure, allowWithoutSafetyCopy)")
        val publish = src.indexOf("restore.publish(staging)")
        assertTrue("stageRestore checks the safety copy", check >= 0)
        assertTrue("before it publishes the staged restore", publish > check)
    }
}
