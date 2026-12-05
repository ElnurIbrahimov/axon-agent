package me.rerere.rikkahub.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/**
 * The one motion system. Every animation asks for a role instead of picking a duration:
 * - spatial: things that move or change size (a pill sliding, a sheet growing, a page);
 * - effects: things that change in place (colour, opacity).
 *
 * Each comes fast, default or slow, all read from [MaterialTheme.motionScheme] (Expressive), so
 * one spring rhythm runs through the app. With the system's "Remove animations" on, every
 * spec snaps. Read it in composition with [AppMotion.current]; build one directly where a
 * lambda is not composable (navigation transitions) from a scheme read in composition.
 */
@Stable
class AppMotion(private val scheme: MotionScheme, val reduced: Boolean) {
    fun <T> fastSpatial(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.fastSpatialSpec()
    fun <T> spatial(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.defaultSpatialSpec()
    fun <T> slowSpatial(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.slowSpatialSpec()
    fun <T> fastEffects(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.fastEffectsSpec()
    fun <T> effects(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.defaultEffectsSpec()
    fun <T> slowEffects(): FiniteAnimationSpec<T> = if (reduced) snap() else scheme.slowEffectsSpec()

    /**
     * Whole pages and other big surfaces. The Expressive spatial spring overshoots by about 1.5%,
     * which on a full-width page opens a gap at the screen edge; pages use the standard scheme's
     * slow spring, which settles without one.
     */
    fun <T> page(): FiniteAnimationSpec<T> = if (reduced) snap() else PageScheme.slowSpatialSpec()

    companion object {
        private val PageScheme = MotionScheme.standard()

        /** Material's emphasized curves, for the few timed (seekable) transitions. */
        val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
        val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

        /** The motion in force here: the theme's scheme, and whether animations are off. */
        val current: AppMotion
            @Composable get() {
                val scheme = MaterialTheme.motionScheme
                val reduced = rememberReducedMotion()
                return remember(scheme, reduced) { AppMotion(scheme, reduced) }
            }
    }
}
