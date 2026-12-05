package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The row the settings search asked for: the page that opens scrolls it into view and pulses
 * it. A request is only good for a few seconds, so a row the page draws some other way (and
 * never claims) does not light up a same-named row later on another page.
 */
object SettingsHighlight {
    data class Request(val title: String, val atMs: Long)

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    const val VALID_MS = 5_000L

    fun request(title: String, nowMs: Long = System.currentTimeMillis()) {
        _pending.value = Request(title, nowMs)
    }

    /** Claims the request when it names [title] and is fresh; true when the row should pulse. */
    fun claim(title: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val request = _pending.value ?: return false
        if (nowMs - request.atMs > VALID_MS) {
            _pending.compareAndSet(request, null)
            return false
        }
        if (!request.title.equals(title, ignoreCase = true)) return false
        return _pending.compareAndSet(request, null)
    }
}

/** Scrolls this row into view and pulses it when the settings search asked for [title]. */
@Composable
internal fun Modifier.settingsHighlight(title: String): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(title) {
        SettingsHighlight.pending.collect { request ->
            if (request != null && SettingsHighlight.claim(title)) {
                // Let the page lay out before scrolling to the row.
                delay(300)
                requester.bringIntoView()
                repeat(2) {
                    pulse.animateTo(1f, tween(280))
                    pulse.animateTo(0f, tween(420))
                }
            }
        }
    }
    val tint = MaterialTheme.colorScheme.primary
    return this
        .bringIntoViewRequester(requester)
        .drawBehind { if (pulse.value > 0f) drawRect(tint.copy(alpha = 0.22f * pulse.value)) }
}
