package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SafeUriHandlerTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun strictActivities() {
        // As on a phone: starting an intent no app handles throws.
        shadowOf(app).checkActivities(true)
    }

    @Test
    fun `a relative link in a reply shows a message instead of crashing the app`() {
        SafeUriHandler(app).openUri("notes/readme.md")

        assertNull(shadowOf(app).nextStartedActivity)
        assertNotNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `a link with a scheme no app handles shows a message instead of crashing the app`() {
        SafeUriHandler(app).openUri("obsidian://open?vault=x")

        assertNotNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `a mail link still opens the mail app`() {
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("mailto:a@b.example")),
            android.content.pm.ResolveInfo().apply {
                activityInfo = android.content.pm.ActivityInfo().apply { packageName = "mail.app"; name = "Compose" }
            },
        )
        SafeUriHandler(app).openUri("mailto:a@b.example")

        assertEquals("mailto:a@b.example", shadowOf(app).nextStartedActivity?.data?.toString())
    }
}
