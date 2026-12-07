package me.rerere.document

import java.io.IOException

/**
 * A document that was refused or cannot be read: a part larger than the cap or packed like a zip
 * bomb, a part that declares a DOCTYPE, or a missing main part. The parsers throw it instead of
 * returning an error text that would pose as the file's content. The message never quotes a name
 * taken from the file.
 */
class DocumentUnreadableException(message: String) : IOException(message)

/** Word, PowerPoint and EPUB text stops at this many characters, followed by a note. */
const val MAX_DOCUMENT_CHARS = 180_000

/** Every part of one PowerPoint or EPUB file together may inflate to at most this much. */
internal const val MAX_TOTAL_INFLATED_BYTES = 100L * 1024 * 1024

internal const val DOCUMENT_TRUNCATED_NOTE =
    "\n[truncated: the document text is longer than $MAX_DOCUMENT_CHARS characters; the rest was not read]"

/** [text] cut at [MAX_DOCUMENT_CHARS] with a note, also when [more] says parts were left unread. */
internal fun capDocumentChars(text: String, more: Boolean = false): String =
    if (!more && text.length <= MAX_DOCUMENT_CHARS) text else text.take(MAX_DOCUMENT_CHARS) + DOCUMENT_TRUNCATED_NOTE

/** Throws once the parts read so far add up to more than [MAX_TOTAL_INFLATED_BYTES]. */
internal fun checkTotalInflated(totalBytes: Long) {
    if (totalBytes > MAX_TOTAL_INFLATED_BYTES) {
        throw DocumentUnreadableException("its parts inflate past ${MAX_TOTAL_INFLATED_BYTES / 1024 / 1024} MB in all")
    }
}
