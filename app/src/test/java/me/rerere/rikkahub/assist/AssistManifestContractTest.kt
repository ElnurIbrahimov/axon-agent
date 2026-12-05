package me.rerere.rikkahub.assist

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1 (SOTA round) - source-scan contract for the digital-assistant registration. These are
 * exactly the pieces a rename/refactor breaks silently: the system only reads the manifest
 * and the interaction XML, so unit tests can't exercise them - but deleting one makes the
 * app vanish from the "Digital assistant app" picker with no error anywhere.
 */
class AssistManifestContractTest {

    @Test
    fun `manifest declares the voice interaction service pair and the panel`() {
        val manifest = File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")

        assertTrue(
            "RikkaAssistService must be declared with BIND_VOICE_INTERACTION",
            manifest.contains("android:name=\".assist.RikkaAssistService\"") &&
                manifest.contains("android.permission.BIND_VOICE_INTERACTION"),
        )
        assertTrue(
            "the VoiceInteractionService action is how the system discovers us",
            manifest.contains("android.service.voice.VoiceInteractionService"),
        )
        assertTrue(
            "the android.voice_interaction meta-data points the system at the session xml",
            manifest.contains("android:name=\"android.voice_interaction\"") &&
                manifest.contains("@xml/interaction_service"),
        )
        assertTrue(
            "the session service must also be declared",
            manifest.contains("android:name=\".assist.RikkaAssistSessionService\""),
        )
        assertTrue(
            "VoiceInteractionServiceInfo rejects the role without a recognitionService",
            manifest.contains("android:name=\".assist.RikkaRecognitionService\"") &&
                manifest.contains("android.permission.BIND_RECOGNITION_SERVICE") &&
                manifest.contains("android.speech.RecognitionService"),
        )
        assertTrue(
            "the assist panel is declared in its own task",
            manifest.contains("android:name=\".ui.activity.AssistActivity\"") &&
                manifest.contains("android:taskAffinity=\"\""),
        )
    }

    @Test
    fun `interaction service xml references a class that exists`() {
        val xml = File("src/main/res/xml/interaction_service.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "supportsAssist must be true or no assist data arrives",
            xml.contains("android:supportsAssist=\"true\""),
        )

        val sessionService = Regex("android:sessionService=\"([\\w.]+)\"")
            .find(xml)
            ?.groupValues
            ?.get(1)
            ?: error("sessionService attribute missing from interaction_service.xml")
        val classFile = File("src/main/java/" + sessionService.replace('.', '/') + ".kt")
        assertTrue("sessionService $sessionService has no source file", classFile.exists())
        assertTrue(
            "sessionService must actually extend VoiceInteractionSessionService",
            classFile.readText().replace("\r\n", "\n").contains("VoiceInteractionSessionService"),
        )

        val recognitionService = Regex("android:recognitionService=\"([\\w.]+)\"")
            .find(xml)
            ?.groupValues
            ?.get(1)
            ?: error("recognitionService attribute missing from interaction_service.xml")
        val recognitionFile = File("src/main/java/" + recognitionService.replace('.', '/') + ".kt")
        assertTrue("recognitionService $recognitionService has no source file", recognitionFile.exists())
        assertTrue(
            "recognitionService must actually extend RecognitionService",
            recognitionFile.readText().replace("\r\n", "\n").contains(": RecognitionService()"),
        )
    }

    @Test
    fun `keyguard support is advertised only with an implementation`() {
        val xml = File("src/main/res/xml/interaction_service.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "supportsLaunchVoiceAssistFromKeyguard must stay advertised (device-validated feature)",
            xml.contains("android:supportsLaunchVoiceAssistFromKeyguard=\"true\""),
        )
        val service = File("src/main/java/me/rerere/rikkahub/assist/RikkaAssistService.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "advertised keyguard support requires the onLaunchVoiceAssistFromKeyguard override; " +
                "the platform default is a no-op, so the lock-screen affordance would silently do nothing",
            service.contains("onLaunchVoiceAssistFromKeyguard"),
        )
    }

    @Test
    fun `the stub recognition service is not selectable as the system default`() {
        val manifest = File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "RikkaRecognitionService must carry the android.speech meta-data so the stub can " +
                "opt out of the system voice-input picker",
            manifest.contains("android:name=\"android.speech\"") &&
                manifest.contains("@xml/recognition_service"),
        )
        val xml = File("src/main/res/xml/recognition_service.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "selectableAsDefault must be false: the stub always answers ERROR_CLIENT, so " +
                "letting the system pick it would break dictation app-wide",
            xml.contains("android:selectableAsDefault=\"false\""),
        )
    }

    @Test
    fun `the keyguard panel never surfaces locked-screen captures`() {
        // Follow-up (found on-device): the platform capture over an occluded keyguard can
        // contain the last foreground app. The service must reset the holder and flag the
        // launch; the panel must null the context when flagged (display, preview and send
        // all read the guarded value) and draw an opaque backdrop.
        val service = File("src/main/java/me/rerere/rikkahub/assist/RikkaAssistService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("AssistContextHolder.reset()"))
        assertTrue(service.contains("EXTRA_FROM_KEYGUARD"))
        val activity = File("src/main/java/me/rerere/rikkahub/ui/activity/AssistActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("if (fromKeyguard) null else assistContextRaw"))
        assertTrue(activity.contains("colorScheme.background"))
        assertTrue(
            "the guard must not depend on the launch path: One UI can deliver a locked " +
                "invocation through the session with no service extra, so the panel must " +
                "also ask KeyguardManager directly",
            activity.contains("isKeyguardLocked"),
        )
    }
}
