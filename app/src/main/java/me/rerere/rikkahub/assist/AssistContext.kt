package me.rerere.rikkahub.assist

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * A1 (SOTA round) - everything captured for one assist invocation. Built by the session
 * from the framework's AssistState / screenshot callbacks and read by the panel
 * (AssistActivity). Process-local, single-slot: the session resets it per invocation and
 * the activity clears it on finish.
 *
 * [screenTexts] is filled in the panel phase (structure traversal); the skeleton wires the
 * carrier so the pipeline is testable end to end from day one.
 */
data class AssistContext(
    val packageName: String? = null,
    val appLabel: String? = null,
    val webUri: String? = null,
    /** Visible text captured from the AssistStructure, deduped, in traversal order. */
    val screenTexts: List<String> = emptyList(),
    /** Text of the focused editable field, when one is focused. */
    val focusedText: String? = null,
    /** Downscaled screenshot of the screen, when the platform provided one. */
    val screenshot: Bitmap? = null,
    val capturedAtMs: Long = 0L,
) {
    val textCharCount: Int get() = screenTexts.sumOf { it.length }
    val hasContent: Boolean
        get() = packageName != null || screenTexts.isNotEmpty() || screenshot != null
}

/**
 * Single-slot handoff between [RikkaAssistSession] (writer) and the panel (reader). Same
 * process by construction (services and activities share the app process), so no binder or
 * serialization is needed - and a StateFlow makes the "screenshot arrived after the panel
 * opened" race a non-event.
 */
object AssistContextHolder {
    private val _latest = MutableStateFlow<AssistContext?>(null)
    val latest: StateFlow<AssistContext?> = _latest.asStateFlow()

    fun set(value: AssistContext?) {
        _latest.value = value
    }

    fun reset() {
        _latest.value = null
    }

    /** Merge-style write: assist callbacks arrive separately (structure, screenshot). */
    fun update(transform: (AssistContext?) -> AssistContext) {
        _latest.update(transform)
    }
}
