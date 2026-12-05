package me.rerere.rikkahub.data.ai.research

/**
 * A research report as the chat shows it once a background run is done: no citation chips, links
 * or lists of sources. The owner found the posted report buried in source chips (often five after
 * one sentence); every source, with its link and quotes, stays on the research card above it.
 */
fun reportForReading(report: String): String {
    var text = READING_CITATION.replace(report, "")
    text = READING_MD_LINK.replace(text) { it.groupValues[1] }
    text = READING_URL.replace(text, "")
    val lines = text.lines()
    val kept = ArrayList<String>(lines.size)
    var inSourceList = false
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.startsWith("## Sources")) {
            inSourceList = true
            continue
        }
        if (inSourceList) {
            if (trimmed.isEmpty() || trimmed.startsWith("- ")) continue
            inSourceList = false
        }
        if (trimmed.startsWith("_Not opened:")) continue
        kept += READING_SPACE_BEFORE_PUNCT.replace(READING_SPACES.replace(line, " "), "$1").trimEnd()
    }
    return kept.joinToString("\n").replace(READING_BLANK_RUN, "\n\n").trim()
}

private val READING_CITATION = Regex("""[ \t]*\[citation,[^\[\]]+\]\([^()\s]+\)""")
private val READING_MD_LINK = Regex("""\[([^\]\n]+)\]\((?:https?://|www\.)[^)\s]+\)""")
private val READING_URL = Regex("""https?://[^\s<>()\[\]]*[^\s<>()\[\].,;:!?'"]""")
private val READING_SPACE_BEFORE_PUNCT = Regex(""" +([.,;:!?])""")
private val READING_SPACES = Regex("""(?<=\S)[ \t]{2,}""")
private val READING_BLANK_RUN = Regex("""\n{3,}""")
