package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Deferred
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.compose.koinInject

/**
 * The settings for the UI. The store is not opened before [restored] (the boot restore gate):
 * the theme composes above RestoreGate, and a store opened while a staged restore is still
 * swapping the settings file in keeps the old file and writes it back over the restored one.
 * Until then this is the same placeholder the store itself starts with.
 */
@Composable
fun rememberUserSettingsState(restored: Deferred<Unit> = bootRestoreGate): State<Settings> {
    val settled = remember(restored) { mutableStateOf(restored.isCompleted) }
    if (!settled.value) {
        LaunchedEffect(restored) {
            restored.await()
            settled.value = true
        }
        return remember { mutableStateOf(Settings.dummy()) }
    }
    val store = koinInject<SettingsStore>()
    return store.settingsFlow.collectAsStateWithLifecycle()
}
