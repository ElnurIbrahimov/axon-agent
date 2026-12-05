package me.rerere.rikkahub.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M37 - privacy pack: redaction at write, secure window, lock-screen notices. */
class PrivacyPackTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `text redaction masks credential pairs`() {
        val out = SecretRedaction.redactText(
            "failed calling https://x/api?api_key=sk-abcdef123456 and token: 'abcdef123456'",
        )
        assertFalse(out.contains("sk-abcdef123456"))
        assertFalse(out.contains("abcdef123456'"))
        assertTrue(out.contains(SecretRedaction.MASK))
        // non-credential text passes through untouched
        assertEquals("ok=1", SecretRedaction.redactText("ok=1"))
    }

    @Test
    fun `scheme-prefixed credentials are masked whole (deep-20 C12)`() {
        val bearer = SecretRedaction.redactText("failed: Authorization: Bearer abc123def456gh")
        assertFalse(bearer.contains("abc123def456gh"))
        assertTrue(bearer.contains(SecretRedaction.MASK))

        val basic = SecretRedaction.redactText("header Basic dXNlcjpwYXNzd29yZA==")
        assertFalse(basic.contains("dXNlcjpwYXNzd29yZA=="))
        assertTrue(basic.contains(SecretRedaction.MASK))

        val bare = SecretRedaction.redactText("used bearer zzq7TokenValue123456")
        assertFalse(bare.contains("zzq7TokenValue123456"))
        assertTrue(bare.contains(SecretRedaction.MASK))
    }

    @Test
    fun `crash scrub, secure window and locked notices are wired`() {
        val crash = repoFile("app/src/main/java/me/rerere/rikkahub/utils/CrashHandler.kt").readText().replace("\r\n", "\n")
        assertTrue(crash.contains("SecretRedaction.redactText("))

        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("FLAG_SECURE"))
        assertTrue(route.contains("settingsFlowRaw.first().displaySetting.secureWindow"))

        val util = repoFile("app/src/main/java/me/rerere/rikkahub/utils/NotificationUtil.kt").readText().replace("\r\n", "\n")
        assertTrue(util.contains("setPublicVersion("))
        assertTrue(util.contains("publicContent"))

        val controller = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(controller.contains("hideNotificationContentOnLockScreen"))
        val nudge = repoFile("app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(nudge.contains("hideNotificationContentOnLockScreen"))
        val cron = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(cron.contains("hideNotificationContentOnLockScreen"))

        val prefs = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(prefs.contains("val secureWindow: Boolean = false"))
        assertTrue(prefs.contains("val hideNotificationContentOnLockScreen: Boolean = true"))
    }
}
