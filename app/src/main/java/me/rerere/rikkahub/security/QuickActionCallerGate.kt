package me.rerere.rikkahub.security

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import me.rerere.rikkahub.ACTION_ASK_CLIPBOARD
import me.rerere.rikkahub.ACTION_NEW_CHAT
import me.rerere.rikkahub.ACTION_OPEN_BACKUP
import me.rerere.rikkahub.ACTION_OPEN_RECORD_REVIEW
import me.rerere.rikkahub.ACTION_OPEN_RUNS
import me.rerere.rikkahub.ACTION_OPEN_SCHEDULED_JOBS
import me.rerere.rikkahub.ACTION_QUICK_ASK
import me.rerere.rikkahub.ACTION_SCREEN_CONTEXT
import me.rerere.rikkahub.ACTION_VOICE
import me.rerere.rikkahub.ui.activity.homeAppPackages
import me.rerere.rikkahub.ui.activity.isTrustedShortcutCaller

/**
 * App-internal / system-launched actions a co-resident app must not be able to fire through
 * the exported RouteActivity: screen capture, clipboard reads, voice, stopping a recording,
 * private pages. ACTION_SEND and ACTION_PROCESS_TEXT stay ungated: their callers are
 * third-party apps by design.
 */
internal val QUICK_ACTION_GATED = setOf(
    ACTION_QUICK_ASK,
    ACTION_NEW_CHAT,
    ACTION_ASK_CLIPBOARD,
    ACTION_VOICE,
    ACTION_SCREEN_CONTEXT,
    ACTION_OPEN_RECORD_REVIEW,
    ACTION_OPEN_RUNS,
    ACTION_OPEN_SCHEDULED_JOBS,
    ACTION_OPEN_BACKUP,
)

/**
 * A gated action runs only for this app's own surfaces (the in-process [me.rerere.rikkahub.QuickActionHandoff]
 * nonce) or a trusted caller (the system, this app, the home app); anyone else is refused.
 */
internal fun quickActionRefused(action: String?, ownSurfaceLaunch: Boolean, trustedCaller: Boolean): Boolean =
    action != null && action in QUICK_ACTION_GATED && !ownSurfaceLaunch && !trustedCaller

/**
 * Whether this intent may open a provider's settings page (the OAuth redirect's extras). Any
 * installed app can start the exported router, so it takes the same proof as the quick actions,
 * or the redirect activity's own in-process nonce ([me.rerere.rikkahub.QuickActionHandoff.PROVIDER_SETTINGS]):
 * on Android 14 a new intent to the running router names no caller, and below 14 no plain start does.
 */
internal fun android.content.Intent.providerSettingsAllowed(ownSurfaceLaunch: Boolean, trustedCaller: Boolean): Boolean =
    ownSurfaceLaunch || trustedCaller || me.rerere.rikkahub.QuickActionHandoff.claim(
        me.rerere.rikkahub.QuickActionHandoff.PROVIDER_SETTINGS,
        getStringExtra(me.rerere.rikkahub.QuickActionHandoff.EXTRA_NONCE),
    )

/** Screen context never captures a locked phone (the assist path refuses it too). */
internal fun KeyguardManager?.blocksScreenContext(): Boolean =
    this?.let { it.isKeyguardLocked || it.isDeviceLocked } == true

/**
 * Exported quick-action caller gate extracted from RouteActivity.
 *
 * The gate resolved the caller in three fallbacks (callingActivity package, callingPackage,
 * and launchedFromPackage on API 34+) and then applied the HOME-app trust rule. Keeping it
 * on the activity mixed routing with permission gating; it is a platform concern with its
 * own name now. The trust decision itself stays in the shared, unit-tested
 * [isTrustedShortcutCaller]/[homeAppPackages] helpers.
 */
internal fun Activity.isTrustedQuickActionCaller(): Boolean {
    val caller = callingActivity?.packageName
        ?: callingPackage
        ?: if (Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
    return isTrustedShortcutCaller(
        caller = caller,
        selfPackage = packageName,
        homePackages = homeAppPackages(packageManager),
    )
}

/**
 * The same trust rule for one known sender: a new intent's own caller (API 35+ hands it to
 * onNewIntent). The activity-level caller above names whoever started the activity first.
 */
internal fun Activity.isTrustedQuickActionCaller(callerPackage: String?): Boolean =
    isTrustedShortcutCaller(
        caller = callerPackage,
        selfPackage = packageName,
        homePackages = homeAppPackages(packageManager),
    )
