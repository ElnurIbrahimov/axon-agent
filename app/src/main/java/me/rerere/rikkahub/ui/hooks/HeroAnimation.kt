package me.rerere.rikkahub.ui.hooks

import androidx.compose.animation.BoundsTransform
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import me.rerere.rikkahub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkahub.ui.theme.AppMotion

/**
 * One element (an assistant's avatar) carried from a list into the page it opens. It travels on
 * the page spring, in step with the page around it; with animations off it simply appears.
 */
@Composable
fun Modifier.heroAnimation(
    key: Any,
): Modifier {
    val motion = AppMotion.current
    if (motion.reduced) return this
    val sharedTransitionScope = LocalSharedTransitionScope.current
    val animatedVisibilityScope = LocalNavAnimatedContentScope.current
    val bounds = remember(motion) { BoundsTransform { _, _ -> motion.page() } }
    return with(sharedTransitionScope) {
        this@heroAnimation.sharedElement(
            sharedContentState = rememberSharedContentState(key),
            animatedVisibilityScope = animatedVisibilityScope,
            boundsTransform = bounds,
        )
    }
}
