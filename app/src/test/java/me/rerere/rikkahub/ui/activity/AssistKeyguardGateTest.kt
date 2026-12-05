package me.rerere.rikkahub.ui.activity

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 C25 + deep-20 C08 - the lock-screen assist panel must require a device unlock
 * before a tool-capable send. deep-20 C08 changed the predicate from the launch-time
 * `fromKeyguard` snapshot to the LIVE keyguard state: a panel opened while unlocked and
 * left on screen when the device locks stayed fully interactive over the keyguard with
 * the full tool surface and no gate.
 */
class AssistKeyguardGateTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `any live-locked device is gated regardless of launch provenance`() {
        assertTrue(requiresUnlockForAssistSend(isKeyguardLocked = true, isDeviceLocked = false))
        assertTrue(requiresUnlockForAssistSend(isKeyguardLocked = false, isDeviceLocked = true))
        assertTrue(requiresUnlockForAssistSend(isKeyguardLocked = true, isDeviceLocked = true))
        // An unlocked device is never gated.
        assertFalse(requiresUnlockForAssistSend(isKeyguardLocked = false, isDeviceLocked = false))
    }

    @Test
    fun `send is gated by live state and the overlay honors secureWindow`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/ui/activity/AssistActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("requiresUnlockForAssistSend(km.isKeyguardLocked, km.isDeviceLocked)"))
        assertFalse(
            "the send gate must not read the launch-time fromKeyguard snapshot",
            activity.contains("requiresUnlockForAssistSend(fromKeyguard"),
        )
        assertTrue(activity.contains("FLAG_SECURE"))
        assertTrue(activity.contains("displaySetting.secureWindow"))
    }
}
