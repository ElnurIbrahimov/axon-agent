package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.pages.assistant.detail.BackgroundPicker
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton

/**
 * 4.3 remainder - per-chat wallpaper: mode chips (Default / Gradient / None) plus the
 * existing assistant image picker (gallery or URL). The image option overrides the mode;
 * Default clears back to the assistant's background.
 */
@Composable
fun WallpaperDialog(
    wallpaper: String?,
    onUpdate: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val isImage = !wallpaper.isNullOrBlank() && wallpaper != "gradient" && wallpaper != "none"
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_wallpaper_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppFilterChip(
                        selected = wallpaper == null,
                        onClick = { onUpdate(null) },
                        label = { Text(stringResource(R.string.chat_wallpaper_default)) },
                    )
                    AppFilterChip(
                        selected = wallpaper == "gradient",
                        onClick = { onUpdate("gradient") },
                        label = { Text(stringResource(R.string.chat_wallpaper_gradient)) },
                    )
                    AppFilterChip(
                        selected = wallpaper == "none",
                        onClick = { onUpdate("none") },
                        label = { Text(stringResource(R.string.chat_wallpaper_none)) },
                    )
                }
                BackgroundPicker(
                    background = if (isImage) wallpaper else null,
                    onUpdate = { onUpdate(it) },
                )
            }
        },
        confirmButton = {
            AppPrimaryButton(onClick = onDismiss) {
                Text(stringResource(R.string.confirm))
            }
        },
    )
}
