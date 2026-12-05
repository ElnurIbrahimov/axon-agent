package me.rerere.rikkahub.ui.components

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.bootRestoreGate

/**
 * Hold the composition until a staged restore has been installed.
 *
 * A restore RENAMES `databases/rikka_hub.db`. If the first screen composes before that swap
 * lands, the first repository opens the old inode: the session then reads pre-restore data
 * after a "restore succeeded" toast, its writes go to an unlinked file, and the still-open
 * connection recreates a `-wal` next to the NEW database, which the next launch tries to
 * recover against a file it does not belong to.
 *
 * Extracted from RouteActivity so the activity keeps its size ratchet (the same reason the
 * Coil configuration lives in its own file) - and because the gate is a rule about this app,
 * not about one activity.
 */
@Composable
fun RestoreGate(content: @Composable () -> Unit) {
    val settled = remember { mutableStateOf(bootRestoreGate.isCompleted) }
    if (!settled.value) {
        LaunchedEffect(Unit) {
            bootRestoreGate.await()
            settled.value = true
        }
    }
    if (settled.value) {
        content()
    } else {
        // Deliberately dependency-free: no repositories, no state holders, nothing that could
        // resolve a DAO before the swap completes.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.Center,
        ) {
            LoadingIndicator()
        }
    }
}
