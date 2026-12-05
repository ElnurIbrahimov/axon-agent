package me.rerere.rikkahub.ui.activity

import android.app.Application
import android.os.Bundle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShortcutCameraRotationTest {

    @Test
    fun `turning the phone in the camera keeps waiting for the photo instead of starting over`() {
        // The activity is recreated with the state it saved before the rotation.
        val saved = Bundle().apply { putString("photo_uri", "content://excp.rikkahub.fileprovider/cache/shortcut_camera_image.jpg") }
        val activity = Robolectric.buildActivity(ShortcutHandlerActivity::class.java).create(saved).get()

        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }
}
