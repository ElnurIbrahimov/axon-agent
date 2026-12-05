package me.rerere.rikkahub.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - quick entry points: the voice-launch revision holder plus source scans
 * pinning the route actions, shortcuts, tile, widget and manifest wiring (no Android
 * runtime in :app unit tests, so the XML/manifest surface is asserted as source text).
 */
class QuickEntryTest {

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

    @Test
    fun `voice launch requests increment monotonically`() {
        val before = PendingVoiceLaunch.requests.value
        PendingVoiceLaunch.request()
        PendingVoiceLaunch.request()
        assertEquals(before + 2, PendingVoiceLaunch.requests.value)
    }

    @Test
    fun `route activity handles every quick-entry action`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        listOf("ACTION_QUICK_ASK", "ACTION_NEW_CHAT", "ACTION_ASK_CLIPBOARD", "ACTION_VOICE").forEach { const ->
            assertTrue("const $const", src.contains("const val $const = "))
        }
        assertTrue("quick ask branch", src.contains("ACTION_QUICK_ASK -> Screen.ShareHandler("))
        assertTrue("new chat branch", src.contains("ACTION_NEW_CHAT -> Screen.Chat(Uuid.random().toString())"))
        assertTrue("clipboard branch reads the clipboard", src.contains("getSystemService(ClipboardManager::class.java)"))
        assertTrue("clipboard empty toast", src.contains("R.string.shortcut_clipboard_empty"))
        assertTrue("voice branch requests the holder", src.contains("PendingVoiceLaunch.request()"))
    }

    @Test
    fun `chat page consumes the voice request with a one-shot claim`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue("observes holder", src.contains("PendingVoiceLaunch.requests.collectAsStateWithLifecycle()"))
        assertTrue("claims the request", src.contains("PendingVoiceLaunch.claim()"))
        assertTrue("starts voice", src.contains("startVoiceMode()"))
        // Ten-lens 09-P1 regression pin: the per-screen revision marker was seeded at 0,
        // so every later-opened chat re-fired a stale request.
        assertTrue("no per-screen revision marker", !src.contains("handledVoiceLaunchRequest"))
    }

    @Test
    fun `each voice request is claimed exactly once`() {
        while (PendingVoiceLaunch.claim()) { /* drain requests left by other tests */ }
        PendingVoiceLaunch.request()
        assertTrue("first claim wins", PendingVoiceLaunch.claim())
        assertTrue("second claim finds nothing", !PendingVoiceLaunch.claim())
    }

    @Test
    fun `two requests produce two claims then stop`() {
        while (PendingVoiceLaunch.claim()) { }
        PendingVoiceLaunch.request()
        PendingVoiceLaunch.request()
        assertTrue(PendingVoiceLaunch.claim())
        assertTrue(PendingVoiceLaunch.claim())
        assertTrue(!PendingVoiceLaunch.claim())
    }

    @Test
    fun `a claimed request is not re-delivered to a later screen`() {
        while (PendingVoiceLaunch.claim()) { }
        PendingVoiceLaunch.request()
        assertTrue("originating screen handles it", PendingVoiceLaunch.claim())
        // A later ChatPage composes and calls claim() once at entry - it must not fire.
        assertTrue("stale request must not re-fire", !PendingVoiceLaunch.claim())
    }

    @Test
    fun `claim without a request returns false`() {
        while (PendingVoiceLaunch.claim()) { }
        assertTrue(!PendingVoiceLaunch.claim())
    }

    @Test
    fun `shortcuts xml declares the three new shortcuts`() {
        val xml = repoFile("app/src/main/res/xml/shortcuts.xml").readText().replace("\r\n", "\n")
        listOf("new_chat", "ask_clipboard", "voice").forEach { id ->
            assertTrue("shortcut $id", xml.contains("android:shortcutId=\"$id\""))
        }
        assertTrue("NEW_CHAT action", xml.contains("me.rerere.rikkahub.action.NEW_CHAT"))
        assertTrue("ASK_CLIPBOARD action", xml.contains("me.rerere.rikkahub.action.ASK_CLIPBOARD"))
        assertTrue("VOICE action", xml.contains("me.rerere.rikkahub.action.VOICE"))
    }

    @Test
    fun `manifest registers the tile widget and quick-ask activity`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue("quick-ask activity", manifest.contains(".ui.activity.QuickAskActivity"))
        assertTrue("quick-ask not exported", manifest.contains("android:name=\".ui.activity.QuickAskActivity\"\n      android:configChanges="))
        assertTrue("tile service", manifest.contains(".service.VoiceTileService"))
        assertTrue("tile binding permission", manifest.contains("android.permission.BIND_QUICK_SETTINGS_TILE"))
        assertTrue("widget receiver", manifest.contains(".widget.QuickAskWidgetProvider"))
        assertTrue("widget meta", manifest.contains("android.appwidget.provider"))
        assertTrue("route singleTask", manifest.contains("android:name=\".RouteActivity\"\n      android:launchMode=\"singleTask\""))
    }

    @Test
    fun `widget and tile intents are immutable, and the widget has Today, not voice`() {
        val widget = repoFile("app/src/main/java/me/rerere/rikkahub/widget/QuickAskWidgetProvider.kt").readText().replace("\r\n", "\n")
        assertTrue("widget immutable", widget.contains("PendingIntent.FLAG_IMMUTABLE"))
        // Premium batch 2 - voice is ruled out; the widget's second pill opens Today.
        assertTrue("widget has no voice action", !widget.contains("ACTION_VOICE"))
        assertTrue("widget today pill", widget.contains("putExtra(EXTRA_OPEN_TODAY, true)"))
        assertTrue("widget quick ask", widget.contains("QuickAskActivity::class.java"))

        val tile = repoFile("app/src/main/java/me/rerere/rikkahub/service/VoiceTileService.kt").readText().replace("\r\n", "\n")
        assertTrue("tile unlocked path", tile.contains("unlockAndRun"))
        assertTrue("tile modern collapse", tile.contains("Build.VERSION_CODES.UPSIDE_DOWN_CAKE"))
        assertTrue("tile immutable", tile.contains("PendingIntent.FLAG_IMMUTABLE"))
    }
}
