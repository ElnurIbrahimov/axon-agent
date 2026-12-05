package me.rerere.rikkahub.ui.components.message

import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.rikkahub.R

/**
 * Inline playback for [me.rerere.ai.ui.UIMessagePart.Audio] parts,
 * driven by a local MediaPlayer (no new dependency, no service coupling). A source that
 * cannot prepare renders nothing; the caller keeps its open-with an-external-app chip as
 * the fallback.
 */
@Composable
internal fun InlineAudioPlayer(url: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var player by remember(url) { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember(url) { mutableStateOf(false) }
    var failed by remember(url) { mutableStateOf(false) }
    var positionMs by remember(url) { mutableLongStateOf(0L) }
    var durationMs by remember(url) { mutableLongStateOf(0L) }

    DisposableEffect(url) {
        onDispose {
            runCatching { player?.release() }
            player = null
        }
    }

    LaunchedEffect(isPlaying, player) {
        while (isPlaying) {
            player?.let { mp -> positionMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L) }
            delay(500)
        }
    }

    if (failed) return

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = {
                    val current = player
                    when {
                        current == null -> {
                            val mp = MediaPlayer()
                            runCatching {
                                mp.setDataSource(context, url.toUri())
                                mp.setOnPreparedListener {
                                    durationMs = it.duration.toLong()
                                    it.start()
                                    isPlaying = true
                                }
                                mp.setOnCompletionListener {
                                    isPlaying = false
                                    positionMs = 0L
                                }
                                mp.setOnErrorListener { _, _, _ ->
                                    failed = true
                                    isPlaying = false
                                    true
                                }
                                mp.prepareAsync()
                            }.onFailure {
                                runCatching { mp.release() }
                                failed = true
                            }
                            player = mp
                        }
                        current.isPlaying -> {
                            runCatching { current.pause() }
                            isPlaying = false
                        }
                        else -> {
                            runCatching { current.start() }
                            isPlaying = true
                        }
                    }
                },
            ) {
                Icon(
                    imageVector = if (isPlaying) HugeIcons.Pause else HugeIcons.Play,
                    contentDescription = stringResource(
                        if (isPlaying) R.string.accessibility_tts_pause else R.string.accessibility_tts_play,
                    ),
                    modifier = Modifier.size(18.dp),
                )
            }
            if (durationMs > 0) {
                Column {
                    LinearProgressIndicator(
                        progress = { if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f },
                        modifier = Modifier.width(72.dp),
                    )
                    Text(
                        text = formatAudioClock(if (positionMs > 0) positionMs else durationMs),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

private fun formatAudioClock(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
