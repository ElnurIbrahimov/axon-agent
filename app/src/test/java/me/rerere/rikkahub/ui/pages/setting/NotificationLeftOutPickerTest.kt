package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The "Apps left out" picker must reach the usual OTP sources: a preinstalled Messages or mail
 * app (a system app never updated) and any app already seen in the history, installed or not.
 * The forward whitelist picker keeps its old list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationLeftOutPickerTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun install(packageName: String, label: String, system: Boolean) {
        val app = ApplicationInfo().apply {
            this.packageName = packageName
            nonLocalizedLabel = label
            flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
        }
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                applicationInfo = app
            },
        )
    }

    @Test
    fun `the left-out picker lists system apps and apps seen in the history`() {
        install("com.android.mms", "Messages", system = true)
        install("com.whatsapp", "WhatsApp", system = false)

        val forward = loadInstalledApps(context).map { it.packageName }
        assertTrue("com.whatsapp" in forward)
        assertFalse("the forward picker keeps leaving system apps out", "com.android.mms" in forward)

        val leftOut = loadInstalledApps(
            context,
            includeSystem = true,
            seen = mapOf("com.gone.app" to "Gone", "com.whatsapp" to "WhatsApp"),
        )
        val byPackage = leftOut.associate { it.packageName to it.label }
        assertEquals("Messages", byPackage["com.android.mms"])
        assertEquals("an app seen in the history but no longer installed", "Gone", byPackage["com.gone.app"])
        assertEquals("listed once", 1, leftOut.count { it.packageName == "com.whatsapp" })
        assertFalse("never Axon itself", context.packageName in byPackage)
    }
}
