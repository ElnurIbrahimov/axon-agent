package me.rerere.rikkahub.ui.components.message

import androidx.annotation.StringRes
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.R

/**
 * The verdict a tool reported about its OWN effect, as shown to the user.
 *
 * 141 of 143 mutating tools now publish `effect` next to `success`. Until now nothing in the UI read it,
 * so a tool that merely DISPATCHED a command - a share sheet opened, a URL handed to an unknown app, a
 * notification posted into a shade we cannot observe - looked exactly like one that verified its result.
 *
 * Returns null when the tool verified its effect (no decoration needed, and the common case) or when no
 * verdict was published at all (older outputs, read-only tools). Returns a short label only for the
 * weaker states, because those are the ones a reader must not mistake for success.
 *
 * Pure, so the mapping is unit-testable; the composable that uses it stays a thin call. The label
 * is a string resource id rather than raw English so the badge is localized like the rest of the row.
 */
@StringRes
internal fun effectBadgeFor(output: JsonElement?): Int? {
    val effect = (output as? JsonObject)
        ?.get("effect")
        ?.let { it as? JsonPrimitive }
        ?.takeIf { it.isString }
        ?.content
        ?: return null
    return when (effect) {
        "verified" -> null
        "dispatched" -> R.string.effect_dispatched
        "unknown" -> R.string.effect_unknown
        "failed" -> R.string.effect_failed
        else -> null
    }
}
