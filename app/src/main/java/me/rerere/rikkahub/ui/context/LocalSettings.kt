package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import me.rerere.rikkahub.data.datastore.Settings

/**
 * Settings for the UI below the nearest provider. A host that forgets to provide them gets
 * the placeholder (defaults, `init = true`, so it can never be written back) instead of a
 * crash: an unprovided read used to take down the floating assistant on its first answer.
 *
 * Dynamic, not static: settings change while the app runs (a launch counter, a background
 * job's timestamp), and a static local redrew every message and markdown block on each
 * change; now only the readers recompose.
 */
val LocalSettings = compositionLocalOf<Settings> { Settings.dummy() }
