package me.rerere.rikkahub.ui.hooks

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext

/** True when the owner turned system animations off ("Remove animations" or a 0x animator scale). */
fun isReducedMotion(resolver: ContentResolver): Boolean =
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/**
 * True for content that stays composed while off screen (the side panel when closed): its
 * motion holds still as with reduced motion, so no ring, dot or sculpture runs a frame loop
 * nobody sees. Its state still shows the moment it is on screen again.
 */
val LocalMotionHeld = compositionLocalOf { false }

/**
 * Follows the system setting live: turning "Remove animations" on or off takes effect at once,
 * not on the next app start. One observer for the whole app. Also true where [LocalMotionHeld].
 */
@Composable
fun rememberReducedMotion(): Boolean = ReducedMotionState.of(LocalContext.current).value || LocalMotionHeld.current

private object ReducedMotionState {
    @Volatile
    private var state: MutableState<Boolean>? = null

    fun of(context: Context): State<Boolean> = state ?: synchronized(this) {
        state ?: run {
            val app = context.applicationContext ?: context
            val created = mutableStateOf(isReducedMotion(app.contentResolver))
            runCatching {
                app.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                    false,
                    object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) {
                            created.value = isReducedMotion(app.contentResolver)
                        }
                    },
                )
            }.onFailure { Log.w("ReducedMotion", "could not follow the animation setting", it) }
            state = created
            created
        }
    }
}
