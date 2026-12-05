package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/**
 * A lazy list item that fades in, glides to its new place and fades out when answered or done,
 * instead of vanishing with a jump. Under reduced motion it simply appears and disappears.
 * It starts a modifier chain from the item's scope (animateItem lives on LazyItemScope), so it
 * cannot be a Modifier extension.
 */
@Suppress("ModifierFactoryExtensionFunction")
@Composable
fun LazyItemScope.appItemMotion(): Modifier =
    if (rememberReducedMotion()) {
        Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)
    } else {
        Modifier.animateItem()
    }
