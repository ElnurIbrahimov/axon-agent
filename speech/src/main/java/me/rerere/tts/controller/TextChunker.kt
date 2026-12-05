package me.rerere.tts.controller

/**
 * Split long text into speakable chunks with basic punctuation-aware grouping.
 */
class TextChunker(
    private val maxChunkLength: Int = 150
) {
    fun split(text: String): List<TtsChunk> {
        if (text.isBlank()) return emptyList()

        val paragraphs = text.split("\n\n")
        val punctuationRegex = "(?<=[。！？，、：;.!?:,\n])".toRegex()

        val chunks = paragraphs.flatMap { paragraph ->
            if (paragraph.isBlank()) emptyList() else {
                // Whether the text had whitespace right before the next segment.
                var spaced = false
                paragraph
                    .split(punctuationRegex)
                    .fold(mutableListOf<StringBuilder>()) { acc, raw ->
                        val seg = raw.trim()
                        if (seg.isNotEmpty()) {
                            // Keep the space the text had between phrases ("there. Another"),
                            // and add none where it had none ("3.5", "你好。今天").
                            val gap = if (acc.isNotEmpty() && (spaced || raw.first().isWhitespace())) " " else ""
                            if (acc.isEmpty() || acc.last().length + gap.length + seg.length > maxChunkLength) {
                                acc.add(StringBuilder(seg))
                            } else {
                                acc.last().append(gap).append(seg)
                            }
                        }
                        if (raw.isNotEmpty()) spaced = raw.last().isWhitespace()
                        acc
                    }
                    // A single segment longer than the cap (no
                    // punctuation for hundreds of chars) must be hard-split: engines
                    // reject or truncate oversize utterances.
                    .flatMap { builder ->
                        val value = builder.toString()
                        if (value.length <= maxChunkLength) listOf(value)
                        else value.chunked(maxChunkLength)
                    }
            }
        }

        return chunks.mapIndexed { index, value ->
            TtsChunk(text = value, index = index)
        }
    }
}

data class TtsChunk(
    val id: java.util.UUID = java.util.UUID.randomUUID(),
    val index: Int,
    val text: String
)

