package me.rerere.rikkahub.assist

import android.app.assist.AssistStructure
import me.rerere.ai.ui.UIMessagePart

/**
 * A1 (SOTA round) - turning framework assist data into what the panel and the model see.
 * [collectScreenText] is the only framework-touching part; everything else is pure and
 * pinned by AssistCaptureTest (the :app test module is JUnit-only by design, so the
 * interesting logic deliberately lives outside the framework classes).
 */

/** Total characters of screen text rendered into a model turn. */
const val ASSIST_CONTEXT_MAX_CHARS = 1800

private const val MAX_NODES = 800
private const val MIN_TEXT_LENGTH = 2

/** Visible text + the focused editable field's text from one AssistStructure. */
fun collectScreenText(structure: AssistStructure): Pair<List<String>, String?> {
    val texts = ArrayList<String>(64)
    var focusedText: String? = null
    var visited = 0
    for (windowIndex in 0 until structure.windowNodeCount) {
        val window = structure.getWindowNodeAt(windowIndex)
        window.title?.toString()?.let { title -> cleanScreenText(title)?.let(texts::add) }
        val root = window.rootViewNode ?: continue
        val stack = ArrayDeque<AssistStructure.ViewNode>()
        stack.addLast(root)
        while (stack.isNotEmpty() && visited < MAX_NODES) {
            val node = stack.removeLast()
            visited++
            val text = cleanScreenText(node.text?.toString() ?: node.contentDescription?.toString())
            if (text != null) {
                // inputType != 0 marks an editable field (the framework ViewNode has no
                // isEditable(); inputType is the reliable editable signal on this SDK).
                if (node.isFocused && node.inputType != 0) focusedText = text else texts += text
            }
            for (childIndex in 0 until node.childCount) {
                stack.addLast(node.getChildAt(childIndex))
            }
        }
    }
    return dedupeScreenTexts(texts) to focusedText
}

/** Normalize one node's text; null when it is noise (too short / symbol-only). */
fun cleanScreenText(raw: String?): String? {
    val collapsed = raw?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    if (collapsed.length < MIN_TEXT_LENGTH) return null
    if (collapsed.none { it.isLetterOrDigit() }) return null
    return collapsed
}

/** Order-preserving exact-dedupe with a total character cap. */
fun dedupeScreenTexts(texts: List<String>, maxChars: Int = ASSIST_CONTEXT_MAX_CHARS): List<String> {
    val seen = HashSet<String>()
    val out = ArrayList<String>(texts.size)
    var used = 0
    for (text in texts) {
        if (!seen.add(text)) continue
        if (used + text.length > maxChars) break
        out += text
        used += text.length
    }
    return out
}

/** The block injected as a text part so the model knows what is on screen. */
fun renderScreenContext(context: AssistContext, maxChars: Int = ASSIST_CONTEXT_MAX_CHARS): String {
    val header = buildString {
        append("[Screen context")
        context.appLabel?.let { append(" — ").append(it.replace('[', '(').replace(']', ')')) }
        context.packageName?.let { append(" (").append(it).append(')') }
        append(']')
    }
    val body = buildString {
        context.webUri?.let { append("Page: ").append(it).append('\n') }
        if (context.screenTexts.isNotEmpty()) {
            append("Visible text:\n")
            append(context.screenTexts.joinToString("\n"))
        } else {
            append("(no readable text was captured)")
        }
        context.focusedText?.let { append("\nCurrently editing: ").append(it) }
    }
    val budget = (maxChars - header.length - 1).coerceAtLeast(64)
    // Screen text may not close or open a screen-context block, or the rest of it would read
    // as the owner's own words once the block is stripped.
    val defused = body.replace(ScreenContextCapture.SCREEN_CONTEXT_END, "(End of screen context)")
        .replace("[Screen context", "(Screen context")
    return header + "\n" + defused.take(budget)
}

/**
 * Parts for one assist turn: the instruction, the rendered screen context (when there is
 * anything to say), and the screenshot when one was captured and enabled.
 */
fun buildAssistParts(
    instruction: String,
    context: AssistContext?,
    includeText: Boolean = true,
    screenshotUri: String? = null,
): List<UIMessagePart> {
    val parts = ArrayList<UIMessagePart>(3)
    parts += UIMessagePart.Text(instruction)
    val hasModelContext = context != null &&
        (context.screenTexts.isNotEmpty() || context.webUri != null || context.focusedText != null)
    if (includeText && hasModelContext) {
        parts += UIMessagePart.Text(renderScreenContext(context!!))
    }
    if (screenshotUri != null) {
        parts += UIMessagePart.Image(url = screenshotUri)
    }
    return parts
}
