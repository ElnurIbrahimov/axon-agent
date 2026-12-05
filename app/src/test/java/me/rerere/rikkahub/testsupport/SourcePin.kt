package me.rerere.rikkahub.testsupport

import java.io.File

/**
 * improve-10 M57 - shared repo-root discovery + whitespace-tolerant source pins.
 * New pin tests import this instead of carrying another private repoFile() copy
 * (the codebase had 124 by the time this landed; migrate opportunistically).
 */
object SourcePin {

    val repoRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return@lazy dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    fun file(relative: String): File = File(repoRoot, relative)

    fun text(relative: String): String = file(relative).readText().replace("\r\n", "\n")

    /**
     * True when the CODE of [source] contains [snippet]. Comments do not count.
     *
     * audit-2026-10-27 5.5 - a pinned call that someone commented out used to satisfy the pin:
     * the test asserted that a string existed in a file, not that the call existed in the code.
     */
    fun contains(source: String, snippet: String): Boolean =
        normalized(stripComments(source)).contains(normalized(snippet))

    /** True when the raw text of [source] contains [snippet], comments included. */
    fun containsRaw(source: String, snippet: String): Boolean =
        normalized(source).contains(normalized(snippet))

    private fun normalized(value: String): String =
        value.replace("\r\n", "\n").lineSequence().joinToString("\n") { it.trim() }

    /**
     * Remove line and block comments while leaving string and char literals intact.
     *
     * Deliberately a small scanner rather than two regexes: `"https://example.com"` and a regex
     * containing a block-comment opener must keep their content, and a naive line strip would eat
     * the rest of those lines - and with them whatever the pin was looking for.
     */
    fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var state = NORMAL
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            when (state) {
                NORMAL -> when {
                    c == '/' && next == '/' -> {
                        state = LINE_COMMENT
                        i += 2
                    }
                    c == '/' && next == '*' -> {
                        state = BLOCK_COMMENT
                        i += 2
                    }
                    c == '"' && isRawOpen(source, i) -> {
                        out.append(RAW_DELIMITER)
                        state = RAW_STRING
                        i += 3
                    }
                    c == '"' -> {
                        out.append(c)
                        state = STRING
                        i++
                    }
                    c == '\'' -> {
                        out.append(c)
                        state = CHAR
                        i++
                    }
                    else -> {
                        out.append(c)
                        i++
                    }
                }

                LINE_COMMENT -> {
                    if (c == '\n') {
                        out.append('\n')
                        state = NORMAL
                    }
                    i++
                }

                BLOCK_COMMENT -> {
                    if (c == '*' && next == '/') {
                        state = NORMAL
                        i += 2
                    } else {
                        if (c == '\n') out.append('\n')
                        i++
                    }
                }

                STRING -> {
                    out.append(c)
                    if (c == '\\' && i + 1 < source.length) {
                        out.append(source[i + 1])
                        i += 2
                    } else {
                        if (c == '"') state = NORMAL
                        i++
                    }
                }

                RAW_STRING -> {
                    if (c == '"' && isRawOpen(source, i)) {
                        out.append(RAW_DELIMITER)
                        state = NORMAL
                        i += 3
                    } else {
                        out.append(c)
                        i++
                    }
                }

                CHAR -> {
                    out.append(c)
                    if (c == '\\' && i + 1 < source.length) {
                        out.append(source[i + 1])
                        i += 2
                    } else {
                        if (c == '\'') state = NORMAL
                        i++
                    }
                }
            }
        }
        return out.toString()
    }

    private fun isRawOpen(source: String, i: Int): Boolean =
        i + 2 < source.length && source[i + 1] == '"' && source[i + 2] == '"'

    private const val RAW_DELIMITER = "\"\"\""
    private const val NORMAL = 0
    private const val LINE_COMMENT = 1
    private const val BLOCK_COMMENT = 2
    private const val STRING = 3
    private const val RAW_STRING = 4
    private const val CHAR = 5
}
