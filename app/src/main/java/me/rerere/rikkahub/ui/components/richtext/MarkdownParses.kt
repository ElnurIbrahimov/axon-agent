package me.rerere.rikkahub.ui.components.richtext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * Parses each text of a streaming message on its own. A `catch` on the whole flow ended it at the
 * first parse error, so the message stopped updating for good; a failed text is now skipped and
 * the next one renders.
 */
internal fun <T : Any> Flow<String>.parsedEach(tag: String, parse: (String) -> T): Flow<Pair<String, T>> =
    mapNotNull { text ->
        try {
            text to parse(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e(tag, "failed to parse markdown", e)
            null
        }
    }
