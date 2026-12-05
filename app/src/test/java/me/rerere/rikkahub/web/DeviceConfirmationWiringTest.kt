package me.rerere.rikkahub.web

import java.io.File
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.4 - the wiring of phone-side confirmation: destructive routes ask
 * the gate first, the phone notification receiver flips it, the browser polls and replays
 * with the single-use header. Source pins across Kotlin + web-ui because no emulator runs
 * in the unit gate.
 */
class DeviceConfirmationWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun route(path: String) = repoFile("app/src/main/java/me/rerere/rikkahub/web/routes/$path").readText().replace("\r\n", "\n")

    @Test
    fun `destructive routes require device confirmation`() {
        val files = route("FilesRoutes.kt")
        assertTrue(files.contains("requireDeviceConfirmation(context, \"Delete file\""))
        val conversations = route("ConversationRoutes.kt")
        assertTrue(conversations.contains("requireDeviceConfirmation("))
        assertTrue(conversations.contains("\"Delete conversation\""))
        val settings = route("SettingsRoutes.kt")
        assertTrue(settings.contains("\"Change MCP configuration\""))
        // scope=always (a standing grant) is refused over the web.
        assertTrue(conversations.contains("scope=always is not available over the web API"))
        assertFalse(
            "the web API must not grant a standing approval",
            conversations.contains("ApprovalScope.Always"),
        )
    }

    @Test
    fun `server exposes the poll endpoint and the phone receiver flips the gate`() {
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/web/WebApiModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("get(\"/device-confirmations/{id}\")"))
        assertTrue(module.contains("DeviceConfirmationHub.gate.state(id)"))
        val receiver = repoFile("app/src/main/java/me/rerere/rikkahub/service/DeviceConfirmationReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(receiver.contains("DeviceConfirmationHub.gate.approve(id)"))
        assertTrue(receiver.contains("DeviceConfirmationHub.gate.deny(id)"))
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains(".service.DeviceConfirmationReceiver"))
        val receiverBlock = manifest.substringAfter(".service.DeviceConfirmationReceiver").take(160)
        assertTrue("the receiver must not be exported", receiverBlock.contains("android:exported=\"false\""))
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue("the confirmation channel must be registered", app.contains("WEB_CONFIRMATION_CHANNEL_ID"))
    }

    @Test
    fun `browser polls then replays with the single-use header`() {
        val api = repoFile("web-ui/app/services/api.ts").readText().replace("\r\n", "\n")
        assertTrue(api.contains("X-Device-Confirmation"))
        assertTrue(api.contains("withDeviceConfirmation"))
        assertTrue(api.contains("device-confirmations/"))
        assertTrue(api.contains("code !== 428"))
        assertTrue("a denial surfaces as a normal error", api.contains("was not approved on the phone"))
    }

    @Test
    fun `an approve is refused while the phone is locked and a deny still works`() {
        // A notification button works from the lock screen, so anyone holding the locked phone
        // could approve a destructive web request with one tap.
        val receiver = SourcePin.stripComments(
            SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/DeviceConfirmationReceiver.kt"),
        )
        val lockCheck = receiver.indexOf("km.isKeyguardLocked || km.isDeviceLocked")
        val approve = receiver.indexOf("DeviceConfirmationHub.gate.approve(id)")
        val deny = receiver.indexOf("DeviceConfirmationHub.gate.deny(id)")
        assertTrue("the approve path checks the lock", lockCheck in 0 until approve)
        assertTrue("the refusal returns before approving", receiver.substring(lockCheck, approve).contains("return"))
        assertTrue("deny is not behind the lock check", deny > approve && !receiver.substring(approve, deny).contains("return"))
        // On Android 12+ the Approve button asks for the unlock first, so a tap is not wasted.
        val notification = SourcePin.text("app/src/main/java/me/rerere/rikkahub/web/DeviceConfirmation.kt")
        assertTrue(SourcePin.contains(notification, ".setAuthenticationRequired(true)"))
    }
}
