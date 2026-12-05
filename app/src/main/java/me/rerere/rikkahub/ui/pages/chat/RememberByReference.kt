package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * 2026-10-03 perf round - `remember` variant keyed by REFERENCE (`===`) instead of equals.
 * Used for the message-group memo: the nodes list is immutable-by-replacement across the
 * codebase (every update does `copy(messageNodes = ...)` with a new list), so a new list
 * instance means new content - and an unchanged instance can reuse the cached value
 * without a deep equals walk. Revert to a content-keyed remember if that invariant breaks.
 */
private class ReferenceMemo<T : Any>(var key: Any?, var value: T?)

@Composable
internal fun <T : Any> rememberByReference(key: Any?, calculation: () -> T): T {
    val holder = remember { ReferenceMemo<T>(null, null) }
    if (holder.key !== key || holder.value == null) {
        holder.key = key
        holder.value = calculation()
    }
    @Suppress("UNCHECKED_CAST")
    return holder.value as T
}

private class ReferenceMemo2<T : Any>(var key: Any?, var key2: Any?, var value: T?)

/** The same, with a second key compared by equals (a search query beside the nodes list). */
@Composable
internal fun <T : Any> rememberByReference(key: Any?, key2: Any?, calculation: () -> T): T {
    val holder = remember { ReferenceMemo2<T>(null, null, null) }
    if (holder.key !== key || holder.key2 != key2 || holder.value == null) {
        holder.key = key
        holder.key2 = key2
        holder.value = calculation()
    }
    @Suppress("UNCHECKED_CAST")
    return holder.value as T
}
