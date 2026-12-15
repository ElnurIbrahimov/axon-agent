package me.rerere.rikkahub.ui.components.ai

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.core.app.ActivityOptionsCompat
import com.dokar.sonner.rememberToasterState
import com.yalantis.ucrop.UCrop
import me.rerere.rikkahub.ui.context.LocalToaster
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A cropped photo or camera shot was never attached: the crop's result deleted the files as soon
 * as it arrived, while the copy into the chat only started a dispatch later, and the empty copy
 * then counted as done. And a shot taken while Android killed the app came back to a screen that
 * no longer knew where the file was.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CropHandoverTest {

    @get:Rule
    val compose = createComposeRule()

    /** Plays the crop activity: writes the cropped image where it was asked to, then answers OK. */
    private class CropActivityStandIn : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            val output = (input as Intent).getParcelableExtra<Uri>(UCrop.EXTRA_OUTPUT_URI)!!
            java.io.File(output.path!!).writeBytes(byteArrayOf(4, 5, 6))
            dispatchResult(requestCode, Activity.RESULT_OK, Intent())
        }
    }

    @Test
    fun `a crop's result is copied before the crop's files are deleted`() {
        // The result deleted the cropped file and the camera shot as soon as it came, while the
        // copy into the chat ran a dispatch later and found nothing to copy.
        val registry = CropActivityStandIn()
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val source = Files.createTempFile("camera_", ".jpg").toFile().apply { writeBytes(byteArrayOf(1)) }
        var copied: ByteArray? = null
        var croppedFile: java.io.File? = null
        var cleanedUp = false
        var launch: ((Uri) -> Unit)? = null
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalToaster provides rememberToasterState()) {
                launch = useCropLauncher(
                    onCroppedImageReady = { uri ->
                        croppedFile = java.io.File(uri.path!!)
                        // The copy into the chat runs off the main thread, after a dispatch.
                        copied = withContext(Dispatchers.IO) { croppedFile!!.readBytes() }
                    },
                    onCleanup = { cleanedUp = true },
                ).second
            }
        }
        compose.runOnIdle { launch!!(Uri.fromFile(source)) }
        compose.waitUntil(timeoutMillis = 5_000) { cleanedUp }

        assertArrayEquals(byteArrayOf(4, 5, 6), copied)
        assertFalse("the cropped file goes once it was copied", croppedFile!!.exists())
    }

    @Test
    fun `the cropped file is read before it is deleted`() = runBlocking {
        val cropped = Files.createTempFile("crop_output", ".jpg").toFile().apply { writeBytes(byteArrayOf(7, 8, 9)) }
        var read: ByteArray? = null

        handOverThenRelease(cropped, use = { file ->
            // The copy runs off the main thread, after a dispatch.
            read = withContext(Dispatchers.IO) { file.readBytes() }
        }) { cropped.delete() }

        assertArrayEquals(byteArrayOf(7, 8, 9), read)
        assertFalse(cropped.exists())
    }

    @Test
    fun `the files go even when the copy is cancelled`() = runBlocking {
        val cropped = Files.createTempFile("crop_output", ".jpg").toFile()
        val started = CompletableDeferred<Unit>()
        val job = async {
            handOverThenRelease(cropped, use = {
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }) { cropped.delete() }
        }
        started.await()
        job.cancel()
        job.join()
        assertFalse(cropped.exists())
    }

    @Test
    fun `a cancelled crop still cleans up`() = runBlocking {
        var released = false
        handOverThenRelease<File>(null, use = { error("nothing to hand over") }) { released = true }
        assertTrue(released)
    }

    @Test
    fun `nothing copied is a failure, not an empty attach`() = runBlocking {
        assertTrue(importAttachments { emptyList<String>() }.isFailure)
        assertEquals(listOf("upload/a.jpg"), importAttachments { listOf("upload/a.jpg") }.getOrNull())
        assertTrue(importAttachments<String> { error("unreadable") }.isFailure)
    }

    @Test
    fun `the camera's file is still known after Android kills the app`() {
        val restoration = StateRestorationTester(compose)
        var pending: MutableState<String?>? = null
        restoration.setContent { pending = rememberPendingFile() }

        compose.runOnIdle { pending!!.value = "/data/cache/camera_1.jpg" }
        pending = null
        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertEquals("/data/cache/camera_1.jpg", pending!!.value) }
    }
}
