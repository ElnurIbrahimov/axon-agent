package me.rerere.rikkahub.ui.activity

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import java.io.File

/**
 * Full-protocol round - pure decision seam for the camera-shortcut caller gate so the
 * rule is unit-testable without a PackageManager: the caller is trusted when it is this
 * app itself or a package that resolves as a HOME app (every launcher, including OEM ones).
 * A null/unverified caller is REJECTED: below API 34 a plain
 * startActivity is indistinguishable from any installed app, matching the documented
 * policy in ExternalAutomationActivity - callers resolve launchedFromPackage (API 34+)
 * before consulting this gate.
 */
internal fun isTrustedShortcutCaller(
    caller: String?,
    selfPackage: String,
    homePackages: Set<String>,
): Boolean = caller == selfPackage || caller in homePackages

/**
 * The HOME-category
 * package set shared by every exported entry-point caller gate. Extracted from the
 * camera-shortcut activity so RouteActivity's quick actions use the same rule.
 *
 * The old implementation also hardcoded `android` and `com.android.shell` as trusted
 * "system-mediated start" callers. That was a blanket trust of the ADB shell and any system
 * UID call into a security gate - not a user-visible allowlist. Every legitimate launcher
 * path resolves as the HOME app that started the activity, so the HOME set (plus this app
 * itself) is the correct trust boundary; a caller that cannot be resolved is rejected.
 * Users who want to drive quick actions from automation must use an explicit in-app path
 * (the web companion / deep links), not package spoofing.
 */
internal fun homeAppPackages(packageManager: PackageManager): Set<String> {
    return runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager
            .queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }
            .toSet()
    }.getOrDefault(emptySet())
}

/** The camera shortcut's hand-over of the [photo] it took to the Share screen. */
internal fun cameraShareIntent(context: Context, photo: Uri): Intent =
    Intent(context, RouteActivity::class.java).apply {
        action = Intent.ACTION_SEND
        // A Uri, as RouteActivity reads it: the String it used to be read back as null
        // and the photo was silently dropped.
        putExtra(Intent.EXTRA_STREAM, photo)
        // The photo lives in this app's own FileProvider, which a share from any other
        // app may not name; the in-process nonce proves this launch is ours.
        putExtra(
            me.rerere.rikkahub.QuickActionHandoff.EXTRA_NONCE,
            me.rerere.rikkahub.QuickActionHandoff.arm(Intent.ACTION_SEND),
        )
    }

class ShortcutHandlerActivity : ComponentActivity() {
    private var photoURI: Uri? = null

    private val requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            launchCamera()
        } else {
            // The shortcut used to vanish silently when the camera
            // permission was denied; say why instead.
            Toast.makeText(this, R.string.shortcut_camera_permission_denied, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) {
            photoURI?.let { startActivity(cameraShareIntent(this, it)) }
        }
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        photoURI?.let { outState.putString(KEY_PHOTO_URI, it.toString()) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rotating the phone in the camera recreated this activity: the photo's address was lost
        // and the camera and permission prompt started over. A recreated activity keeps the
        // address and waits for the camera's result instead.
        if (savedInstanceState != null) {
            photoURI = savedInstanceState.getString(KEY_PHOTO_URI)?.let(Uri::parse)
            return
        }
        // Full-protocol round - the exported VIEW filter is required for the launcher's
        // camera shortcut, but any installed app could ride it to pop the camera UI and
        // the permission prompt. Accept a VERIFIED caller
        // only: callingPackage covers result-based starts, launchedFromPackage (API 34+)
        // covers plain launcher starts; anything unresolved is refused.
        // The launcher's camera shortcut comes through the non-exported gateway, whose in-process
        // nonce proves it on Android 8-13 too, where a plain start names no caller.
        val ownShortcut = me.rerere.rikkahub.QuickActionHandoff.claim(
            intent.action,
            intent.getStringExtra(me.rerere.rikkahub.QuickActionHandoff.EXTRA_NONCE),
        )
        val caller = callingPackage
            ?: if (android.os.Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
        if (!ownShortcut && !isTrustedShortcutCaller(caller)) {
            Log.w(TAG, "ignoring shortcut intent from $caller")
            finish()
            return
        }
        requestPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun isTrustedShortcutCaller(caller: String?): Boolean =
        isTrustedShortcutCaller(caller, packageName, homeAppPackages(packageManager))

    private companion object {
        const val TAG = "ShortcutHandler"
        const val KEY_PHOTO_URI = "photo_uri"
    }

    private fun launchCamera() {
        val imageFile = File(cacheDir, "shortcut_camera_image.jpg")
        photoURI = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", imageFile)
        photoURI?.let {
            takePictureLauncher.launch(it)
        } ?: finish()
    }
}
