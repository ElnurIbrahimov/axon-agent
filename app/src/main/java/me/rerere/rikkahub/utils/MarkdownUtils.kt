package me.rerere.rikkahub.utils

/**
 * 移除字符串中的Markdown格式
 * @return 移除Markdown格式后的纯文本
 *
 * [cacheHtml]: keep the HTML read as drawn for this text (find, which reads every finished message
 * again on each refresh). [parseHtml] false: tags are taken out in one linear pass instead of read
 * through the Markdown parse (a search drawn in composition).
 */
fun String.stripMarkdown(cacheHtml: Boolean = false, parseHtml: Boolean = true): String {
    // Citation chips go first: the link rule below would read them aloud as "citation, host".
    return me.rerere.rikkahub.ui.components.message.cleanSpokenText(this)
        // 移除代码块 (```...``` 和 `...`)
        .replace(Regex("```[\\s\\S]*?```|`[^`]*?`"), "")
        // HTML the reply draws as styles or structure, not as text (<kbd>, <span style>, a
        // <details>): read-along and find-in-chat then match the words on screen.
        .let {
            if (parseHtml) {
                me.rerere.rikkahub.ui.components.richtext.htmlAsDrawn(it, cache = cacheHtml)
            } else {
                me.rerere.rikkahub.ui.components.richtext.htmlTagsDropped(it)
            }
        }
        // 移除图片和链接，但保留其文本内容
        .replace(Regex("!?\\[([^\\]]+)\\]\\([^\\)]*\\)"), "$1")
        // 移除加粗和斜体 (先处理两个星号的)
        .replace(Regex("\\*\\*([^*]+?)\\*\\*"), "$1")
        .replace(Regex("\\*([^*]+?)\\*"), "$1")
        // 移除下划线
        .replace(Regex("__([^_]+?)__"), "$1")
        .replace(Regex("_([^_]+?)_"), "$1")
        // 移除删除线
        .replace(Regex("~~([^~]+?)~~"), "$1")
        // 移除标题标记 (多行模式)
        .replace(Regex("(?m)^#+\\s*"), "")
        // 移除列表标记 (多行模式)
        .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        .replace(Regex("(?m)^\\s*\\d+\\.\\s+"), "")
        // 移除引用标记 (多行模式)
        .replace(Regex("(?m)^>\\s*"), "")
        // 移除水平分割线
        .replace(Regex("(?m)^(\\s*[-*_]){3,}\\s*$"), "")
        // 将多个换行符压缩，以保留段落
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

/** A thinking title: a bold line on its own. */
private val THINKING_TITLE_LINE = Regex("^\\*\\*(.+?)\\*\\*$")

/** How far back from the end a thinking title is looked for: titles are recent. */
internal const val THINKING_TITLE_TAIL_LINES = 64

/**
 * The newest bold line standing on its own in the last [THINKING_TITLE_TAIL_LINES] lines, or null.
 * It runs on every streamed chunk of a thought, so it walks back from the end without splitting
 * the whole text (a 300-line thought used to cost 300 Regex compiles per chunk).
 */
fun String.extractThinkingTitle(): String? {
    var end = length
    var scanned = 0
    while (end >= 0 && scanned < THINKING_TITLE_TAIL_LINES) {
        val start = lastIndexOf('\n', end - 1) + 1
        val line = substring(start, end).trim()
        if (line.length > 4) {
            THINKING_TITLE_LINE.find(line)?.let { match ->
                return match.groupValues[1].trim().takeUnless { it.isBlank() }
            }
        }
        scanned++
        if (start == 0) break
        end = start - 1
    }
    return null
}
