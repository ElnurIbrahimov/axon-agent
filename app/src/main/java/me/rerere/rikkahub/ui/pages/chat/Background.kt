package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant

/** 4.3 remainder - what the chat background draws for one conversation. */
sealed interface WallpaperMode {
    data object None : WallpaperMode
    data object Gradient : WallpaperMode
    data class Image(val ref: String) : WallpaperMode
}

/**
 * Per-conversation wallpaper resolution (pure; unit-tested):
 * - "none" forces no background, "gradient" forces the mesh gradient;
 * - any other non-blank value is an image ref;
 * - blank/null inherits the assistant (gradient flag > background image > none).
 */
fun resolveWallpaper(
    conversationWallpaper: String?,
    assistantGradient: Boolean,
    assistantBackground: String?,
): WallpaperMode = when {
    conversationWallpaper == "none" -> WallpaperMode.None
    conversationWallpaper == "gradient" -> WallpaperMode.Gradient
    !conversationWallpaper.isNullOrBlank() -> WallpaperMode.Image(conversationWallpaper)
    assistantGradient -> WallpaperMode.Gradient
    assistantBackground != null -> WallpaperMode.Image(assistantBackground)
    else -> WallpaperMode.None
}

@Composable
fun AssistantBackground(
    setting: Settings,
    modifier: Modifier,
    conversationWallpaper: String? = null,
) {
    val assistant = setting.getCurrentAssistant()
    when (val mode = resolveWallpaper(conversationWallpaper, assistant.useGradientBackground, assistant.background)) {
        is WallpaperMode.None -> Unit

        is WallpaperMode.Gradient -> MeshGradientBackground(modifier = modifier)

        is WallpaperMode.Image -> {
            val backgroundColor = MaterialTheme.colorScheme.background
            val backgroundOpacity = assistant.backgroundOpacity.coerceIn(0f, 1f)
            Box(modifier = modifier) {
                AsyncImage(
                    model = mode.ref,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(backgroundOpacity)
                )

                // 全屏渐变遮罩
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    backgroundColor.copy(alpha = 0.2f),
                                    backgroundColor.copy(alpha = 0.5f)
                                )
                            )
                        )
                )
            }
        }
    }
}
