package me.rerere.rikkahub.security

import android.Manifest
import android.app.Application
import android.content.Intent
import me.rerere.rikkahub.ACTION_ASK_CLIPBOARD
import me.rerere.rikkahub.ACTION_CAMERA_SHORTCUT
import me.rerere.rikkahub.ACTION_NEW_CHAT
import me.rerere.rikkahub.ACTION_SCREEN_CONTEXT
import me.rerere.rikkahub.ACTION_VOICE
import me.rerere.rikkahub.QuickActionGatewayActivity
import me.rerere.rikkahub.QuickActionHandoff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.activity.CodexOAuthRedirectActivity
import me.rerere.rikkahub.ui.activity.GeminiOAuthRedirectActivity
import me.rerere.rikkahub.ui.activity.ShortcutHandlerActivity
import me.rerere.rikkahub.ui.activity.isTrustedShortcutCaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/**
 * The launcher's static shortcuts and the OAuth redirect, as the phone runs them.
 *
 * The shortcuts went straight to the exported RouteActivity: on Android 8-13 a plain start names
 * no caller, so the quick-action gate refused every one ("ignoring quick action"). They also named
 * no target package, so they were implicit intents no filter matched. Now each names this app's
 * package and the non-exported gateway, which arms the in-process nonce and forwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StaticShortcutsTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    private data class StaticShortcut(val id: String, val icon: Int, val action: String?, val targetPackage: String?, val targetClass: String?)

    /** The compiled res/xml/shortcuts.xml, read the way the launcher's ShortcutParser reads it. */
    private fun shortcuts(): List<StaticShortcut> {
        val ns = "http://schemas.android.com/apk/res/android"
        val parser = app.resources.getXml(R.xml.shortcuts)
        val out = mutableListOf<StaticShortcut>()
        var id: String? = null
        var icon = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "shortcut" -> {
                    id = parser.getAttributeValue(ns, "shortcutId")
                    icon = parser.getAttributeResourceValue(ns, "icon", 0)
                }
                "intent" -> {
                    val pkgRes = parser.getAttributeResourceValue(ns, "targetPackage", 0)
                    val pkg = if (pkgRes != 0) app.getString(pkgRes) else parser.getAttributeValue(ns, "targetPackage")
                    out += StaticShortcut(
                        id = id.orEmpty(),
                        icon = icon,
                        action = parser.getAttributeValue(ns, "action"),
                        targetPackage = pkg,
                        targetClass = parser.getAttributeValue(ns, "targetClass"),
                    )
                }
            }
        }
        return out
    }

    @Test
    fun `every static shortcut starts the gateway in this app's own package`() {
        val all = shortcuts()
        assertEquals(
            mapOf(
                "camera" to ACTION_CAMERA_SHORTCUT,
                "new_chat" to ACTION_NEW_CHAT,
                "ask_clipboard" to ACTION_ASK_CLIPBOARD,
                "voice" to ACTION_VOICE,
                "screen_context" to ACTION_SCREEN_CONTEXT,
            ),
            all.associate { it.id to it.action },
        )
        for (shortcut in all) {
            // The variant's own application id (.debug, .foss...), which the launcher starts as.
            assertEquals(shortcut.id, me.rerere.rikkahub.BuildConfig.APPLICATION_ID, shortcut.targetPackage)
            assertEquals(shortcut.id, QuickActionGatewayActivity::class.java.name, shortcut.targetClass)
        }
        assertEquals(R.drawable.ic_lucide_scan, all.single { it.id == "screen_context" }.icon)
    }

    private fun throughGateway(action: String): Intent {
        val gateway = Robolectric.buildActivity(
            QuickActionGatewayActivity::class.java,
            Intent(action).setClassName(app, QuickActionGatewayActivity::class.java.name),
        ).create().get()
        assertTrue("the trampoline leaves at once", gateway.isFinishing)
        val next: Intent? = shadowOf(gateway).nextStartedActivity
        assertNotNull("the gateway forwards", next)
        return next!!
    }

    @Test
    fun `a quick-action shortcut reaches the router with a nonce the gate accepts`() {
        for (action in listOf(ACTION_NEW_CHAT, ACTION_ASK_CLIPBOARD, ACTION_VOICE, ACTION_SCREEN_CONTEXT)) {
            val forwarded = throughGateway(action)
            assertEquals(RouteActivity::class.java.name, forwarded.component?.className)
            assertEquals(action, forwarded.action)
            val own = QuickActionHandoff.claim(forwarded.action, forwarded.getStringExtra(QuickActionHandoff.EXTRA_NONCE))
            // Android 13: no caller can be named, so the nonce alone must open the gate.
            assertFalse(action, quickActionRefused(action, ownSurfaceLaunch = own, trustedCaller = false))
        }
    }

    @Test
    fun `the camera shortcut opens the camera screen on Android 13`() {
        val forwarded = throughGateway(ACTION_CAMERA_SHORTCUT)
        assertEquals(ShortcutHandlerActivity::class.java.name, forwarded.component?.className)

        val camera = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, forwarded).create().get()
        assertFalse("the gateway's start is accepted", camera.isFinishing)
        val asked = shadowOf(camera).lastRequestedPermission
        assertNotNull("it asks for the camera", asked)
        assertTrue(asked!!.requestedPermissions.contains(Manifest.permission.CAMERA))
    }

    @Test
    fun `another app's plain start of the camera screen is still refused`() {
        val forged = Intent(ACTION_CAMERA_SHORTCUT)
            .setClassName(app, ShortcutHandlerActivity::class.java.name)
            .putExtra(QuickActionHandoff.EXTRA_NONCE, "guessed")
        val camera = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, forged).create().get()
        assertTrue(camera.isFinishing)
        assertEquals(null, shadowOf(camera).lastRequestedPermission)
    }

    @Test
    fun `the OAuth redirect opens provider settings where the router names no caller`() {
        // One at a time: the handoff holds one pending start, as the phone does.
        val redirects: List<() -> android.app.Activity> = listOf(
            { Robolectric.buildActivity(CodexOAuthRedirectActivity::class.java).create().get() },
            { Robolectric.buildActivity(GeminiOAuthRedirectActivity::class.java).create().get() },
        )
        for (start in redirects) {
            val activity = start()
            val name = activity.javaClass.simpleName
            val forwarded: Intent = shadowOf(activity).nextStartedActivity ?: error("$name started nothing")
            assertEquals(RouteActivity::class.java.name, forwarded.component?.className)
            // Android 14 new intent to the running router: no caller, no quick-action nonce.
            assertTrue(name, forwarded.providerSettingsAllowed(ownSurfaceLaunch = false, trustedCaller = false))
            assertFalse("single use", forwarded.providerSettingsAllowed(ownSurfaceLaunch = false, trustedCaller = false))
        }
    }

    @Test
    fun `another app cannot open provider settings`() {
        val forged = Intent().setClassName(app, RouteActivity::class.java.name)
            .putExtra(RouteActivity.EXTRA_OPEN_CODEX_SETTINGS, true)
        assertFalse(forged.providerSettingsAllowed(ownSurfaceLaunch = false, trustedCaller = false))
        QuickActionHandoff.arm(QuickActionHandoff.PROVIDER_SETTINGS)
        assertFalse(forged.putExtra(QuickActionHandoff.EXTRA_NONCE, "guessed").providerSettingsAllowed(false, false))
        // The proof the quick actions take still counts.
        assertTrue(forged.providerSettingsAllowed(ownSurfaceLaunch = false, trustedCaller = true))
        assertTrue(forged.providerSettingsAllowed(ownSurfaceLaunch = true, trustedCaller = false))
    }

    @Test
    fun `shortcut trust is the home apps and this app, with no system-package backdoor`() {
        val homes = setOf("com.android.launcher3")
        assertTrue(isTrustedShortcutCaller("excp.rikkahub", "excp.rikkahub", homes))
        assertTrue(isTrustedShortcutCaller("com.android.launcher3", "excp.rikkahub", homes))
        assertFalse(isTrustedShortcutCaller("com.android.shell", "excp.rikkahub", homes))
        assertFalse(isTrustedShortcutCaller("android", "excp.rikkahub", homes))
        assertFalse(isTrustedShortcutCaller(null, "excp.rikkahub", homes))
    }
}
