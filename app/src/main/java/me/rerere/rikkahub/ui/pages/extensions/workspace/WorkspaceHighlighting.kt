package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.highlight.CodeHighlighter

/**
 * improvement I5.2 - maps a workspace file name to a highlighter language id, or null for
 * plain text. The highlighter's alias table already covers most extensions directly
 * ("kt", "js", "py", "yml", "toml", ...); this adds the name-only files ("Dockerfile")
 * and the short list of extension aliases the table cannot know ("htm", "scss").
 */
internal fun workspaceHighlightLanguage(fileName: String, highlighter: CodeHighlighter): String? {
    val lower = fileName.lowercase()
    if (lower == "dockerfile" || lower.startsWith("dockerfile.")) return "dockerfile"
    val extension = lower.substringAfterLast('.', "")
    if (extension.isEmpty()) return null
    if (highlighter.supports(extension)) return extension
    val mapped = when (extension) {
        "htm" -> "html"
        "scss", "sass", "less" -> "css"
        else -> return null
    }
    return mapped.takeIf { highlighter.supports(it) }
}
