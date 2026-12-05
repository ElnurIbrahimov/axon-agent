package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.Screen

/**
 * The pages the owner pinned from More onto the sidebar, in the order pinned. Kept in this
 * phone's preferences: a layout choice, not data.
 */
object SidebarPins {
    private const val PREFS = "sidebar_pins"
    private const val KEY = "pins"
    private const val SEPARATOR = ","

    private val state = MutableStateFlow<List<String>?>(null)

    /** The pinned pages' keys; read once from preferences. */
    fun pins(context: Context): StateFlow<List<String>?> {
        if (state.value == null) {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "").orEmpty()
            state.value = raw.split(SEPARATOR).filter { it.isNotBlank() }
        }
        return state.asStateFlow()
    }

    /** Pins [key] at the end, or unpins it. */
    fun toggle(context: Context, key: String) {
        val current = pins(context).value.orEmpty()
        val next = togglePin(current, key)
        state.value = next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY, next.joinToString(SEPARATOR)) }
    }
}

/** A page's pin key: its screen's name. */
internal fun pinKey(screen: Screen): String = screen::class.simpleName.orEmpty()

internal fun togglePin(pins: List<String>, key: String): List<String> =
    if (key in pins) pins - key else pins + key

/** The More pages to show on the sidebar, in pin order. */
internal fun pinnedDestinations(pins: List<String>, from: List<SidebarDestination>): List<SidebarDestination> =
    pins.mapNotNull { key -> from.firstOrNull { pinKey(it.screen) == key } }
