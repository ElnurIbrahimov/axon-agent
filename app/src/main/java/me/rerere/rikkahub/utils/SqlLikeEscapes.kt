package me.rerere.rikkahub.utils

/**
 * Escape LIKE metacharacters so user input matches literally, paired with
 * an ESCAPE clause on the query side. Backslash first so the backslashes added for `%`/`_`
 * are not doubled again themselves.
 */
internal fun escapeLikeWildcards(value: String): String =
    value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
