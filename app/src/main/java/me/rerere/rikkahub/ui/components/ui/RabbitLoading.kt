package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState

/**
 * The "working" mark under a reply being prepared. With the app-icon style on (the default) it
 * is the Axon orb in its working state, the same object as the floating bubble and the assistant
 * panel; RikkaHub's animated rabbit used to stand here. Off: Material's loading indicator.
 */
@Composable
fun RabbitLoadingIndicator(modifier: Modifier = Modifier) {
    val useAppIconStyleLoadingIndicator = LocalSettings.current.displaySetting.useAppIconStyleLoadingIndicator
    if (useAppIconStyleLoadingIndicator) {
        BoxWithConstraints(modifier = modifier) {
            AxonOrb(state = OrbState.WORKING, size = minOf(maxWidth, maxHeight))
        }
    } else {
        ContainedLoadingIndicator(
            modifier = modifier,
        )
    }
}
