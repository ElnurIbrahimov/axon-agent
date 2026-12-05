package me.rerere.rikkahub.ui.activity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol round - the camera-shortcut activity is exported (the launcher needs it), so
 * its caller gate is the only thing separating a launcher tap from any installed app popping
 * the camera UI + permission prompt. The pure decision seam is pinned here; the activity
 * supplies the HOME-app set (plus `android`/`com.android.shell` for system-mediated starts).
 */
class ShortcutCallerGateTest {

    private val self = "me.rerere.rikkahub"
    private val homes = setOf(
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
    )

    @Test
    fun `self and launcher callers pass, an unverified null caller is refused`() {
        // Ten-lens 2026-10-11 L9-F1 - null means UNVERIFIED (a plain startActivity from any
        // installed app), so it is refused; the activities resolve launchedFromPackage
        // (API 34+) before consulting this gate.
        assertFalse(isTrustedShortcutCaller(null, self, homes))
        assertTrue(isTrustedShortcutCaller(self, self, homes))
        assertTrue(isTrustedShortcutCaller("com.sec.android.app.launcher", self, homes))
        // The activity adds these two to the set before delegating (LauncherApps-mediated
        // starts can present as the system rather than the launcher).
        val withSystem = homes + setOf("android", "com.android.shell")
        assertTrue(isTrustedShortcutCaller("android", self, withSystem))
        assertTrue(isTrustedShortcutCaller("com.android.shell", self, withSystem))
    }

    @Test
    fun `foreign apps are refused`() {
        assertFalse(isTrustedShortcutCaller("com.example.evil", self, homes))
        assertFalse(isTrustedShortcutCaller("com.android.chrome", self, homes))
    }
}
