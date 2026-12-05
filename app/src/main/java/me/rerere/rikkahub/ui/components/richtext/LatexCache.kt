package me.rerere.rikkahub.ui.components.richtext

/** One formula typeset at one size and colour (and, for an inline formula split to wrap, one width). */
internal data class LatexKey(
    val latex: String,
    val fontPx: Float,
    val color: Int,
    val background: Int = 0,
    val maxWidthPx: Float = 0f,
)

/**
 * A bounded LRU of typeset formulas. JLatexMath parses and lays out a formula from scratch each
 * time, and a streaming paragraph is rebuilt on every reveal step, so the same formula used to be
 * typeset many times a second on the main thread (G12). Here [render] runs on a miss only, one
 * typeset at a time whichever thread asks; a failed typeset is remembered too.
 */
internal class LatexCache<T>(private val maxEntries: Int, private val render: (LatexKey) -> T) {

    /** A cached typeset (its value may be null or empty when the formula could not be typeset). */
    class Hit<T>(val value: T)

    private val entries = object : LinkedHashMap<LatexKey, Hit<T>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LatexKey, Hit<T>>?): Boolean = size > maxEntries
    }

    val size: Int get() = synchronized(entries) { entries.size }

    /** The typeset formula if it is cached, without typesetting it. */
    fun peek(key: LatexKey): Hit<T>? = synchronized(entries) { entries[key] }

    /** The typeset formula: from the cache, or typeset now on the calling thread. */
    fun get(key: LatexKey): T {
        peek(key)?.let { return it.value }
        synchronized(TYPESET_LOCK) {
            // Another thread may have typeset it while this one waited.
            peek(key)?.let { return it.value }
            val value = render(key)
            synchronized(entries) { entries[key] = Hit(value) }
            return value
        }
    }
}

/** JLatexMath keeps shared state; typesets from the main thread and the background never overlap. */
private val TYPESET_LOCK = Any()
