package me.rerere.rikkahub.share

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.QuickActionHandoff
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.activity.ShortcutHandlerActivity
import me.rerere.rikkahub.ui.activity.cameraShareIntent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The launcher's "Take picture" shortcut hands its photo (a file in this app's own FileProvider)
 * to the Share screen with a one-time in-process nonce. The router claimed that nonce twice, and
 * the second claim always failed, so the photo was dropped on every launch. These drive the real
 * intent the shortcut sends through RouteActivity, as a cold start and as a new intent, and check
 * that another app still cannot hand over one of this app's own files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CameraShortcutShareTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val photo = Uri.parse("content://${BuildConfig.APPLICATION_ID}.fileprovider/cache/shortcut_camera_image.jpg")

    /** RouteActivity created with [launch], started by [caller]; its pages are a plain stack here. */
    private fun route(launch: Intent, caller: ComponentName): Pair<ActivityController<RouteActivity>, NavBackStack<NavKey>> {
        val controller = Robolectric.buildActivity(RouteActivity::class.java, launch)
        val stack = NavBackStack<NavKey>(Screen.Setting)
        controller.get().navStack = stack
        shadowOf(controller.get()).setCallingActivity(caller)
        controller.create()
        return controller to stack
    }

    private val shortcut get() = ComponentName(app, ShortcutHandlerActivity::class.java)
    private val otherApp = ComponentName("com.example.other", "com.example.other.ShareActivity")

    private fun NavBackStack<NavKey>.sharedStreams(): List<String> = (last() as Screen.ShareHandler).streamUris

    @Test
    fun `the shortcut's photo reaches the Share screen on a cold start`() {
        val (_, stack) = route(cameraShareIntent(app, photo), shortcut)

        assertEquals(listOf(photo.toString()), stack.sharedStreams())
    }

    @Test
    fun `the shortcut's photo reaches the Share screen when the app is already open`() {
        val (controller, stack) = route(Intent(app, RouteActivity::class.java).setAction(Intent.ACTION_MAIN), shortcut)
        val camera = cameraShareIntent(app, photo)

        controller.newIntent(camera)
        assertEquals(listOf(photo.toString()), stack.sharedStreams())

        // The nonce is single-shot: the same intent delivered again is a stranger's.
        controller.newIntent(Intent(camera))
        assertEquals(emptyList<String>(), stack.sharedStreams())
    }

    @Test
    fun `another app cannot hand over one of this app's own files`() {
        val foreign = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, photo).putExtra(Intent.EXTRA_TEXT, "look")
        val (controller, stack) = route(foreign, otherApp)
        assertEquals("look", (stack.last() as Screen.ShareHandler).text)
        assertEquals(emptyList<String>(), stack.sharedStreams())

        // A made-up nonce does not open it either, cold or as a new intent.
        val forged = Intent(foreign).putExtra(QuickActionHandoff.EXTRA_NONCE, "forged")
        controller.newIntent(forged)
        assertEquals(emptyList<String>(), stack.sharedStreams())
        val (_, coldStack) = route(forged, otherApp)
        assertEquals(emptyList<String>(), coldStack.sharedStreams())
    }

    @Test
    fun `another app's own content still comes through`() {
        val theirs = Uri.parse("content://com.example.other.files/shared/receipt.jpg")
        val (_, stack) = route(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, theirs), otherApp)

        assertEquals(listOf(theirs.toString()), stack.sharedStreams())
    }
}
