package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart

/**
 * Content key for `remember(partsKey)` in the chat renderer.
 *
 * Folds EVERY part's value hash, not just the tail: a tool flipping
 * Auto -> Pending -> executed, a finished tool folding back its output, or the
 * citations swap on the last Result must all invalidate the grouping. The previous
 * `size + tailHash` key missed non-tail updates, leaving finished tools rendered
 * "running" until some unrelated part changed.
 *
 * Parts are (mostly) data classes whose `hashCode` reflects current field values, so
 * O(N) hashing per recomposition is both correct for in-place `var` mutations and
 * cheap enough at chat-part counts.
 */
internal fun partsContentKey(parts: List<UIMessagePart>): Int = parts.hashCode()
