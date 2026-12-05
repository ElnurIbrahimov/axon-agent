package me.rerere.rikkahub.assist

import android.graphics.Bitmap
import android.util.Log
import java.io.ByteArrayOutputStream
import me.rerere.rikkahub.service.RikkaAccessibilityService

/**
 * SOTA plan 5.2 - on-demand screen capture for the "screen context" quick action: the
 * accessibility tree's visible text (deduped, capped) plus one screenshot, both staged
 * in a chat by the share flow. Requires the accessibility service; every failure path
 * degrades to a Result the caller can surface instead of throwing.
 */
object ScreenContextCapture {

    const val MAX_TEXTS = 200
    const val MAX_TEXT_CHARS = 4000
    private const val TAG = "ScreenContext"

    /** Where the staged screen text ends, so his words typed after it stay his. */
    const val SCREEN_CONTEXT_END = "[End of screen context]"

    data class Result(
        val summary: String,
        val pngBytes: ByteArray?,
        val failure: String?,
        val packageName: String? = null,
    ) {
        val hasContent: Boolean get() = summary.isNotBlank() || pngBytes != null

        /**
         * The text the tile stages in the composer: marked as screen context at both ends, so
         * the agent's outside-text checks see it and his own words around it stay his. Screen
         * text (or an app's name) that spells a marker gets parentheses instead of brackets, so
         * it cannot end the block early and pass the rest as his words.
         */
        fun stagedText(appLabel: String?): String = buildString {
            append("[Screen context")
            appLabel?.let { append(" — ").append(it.replace('[', '(').replace(']', ')')) }
            packageName?.let { append(" (").append(it).append(')') }
            append("]\n")
            append(defused(summary.ifBlank { "(no readable text was captured)" })).append('\n').append(SCREEN_CONTEXT_END)
        }

        private fun defused(text: String): String =
            text.replace(SCREEN_CONTEXT_END, "(End of screen context)").replace("[Screen context", "(Screen context")
    }

    /**
     * Captures the current screen. Pass [service] explicitly from tests; production uses
     * the live accessibility-service singleton.
     */
    suspend fun capture(
        service: RikkaAccessibilityService? = RikkaAccessibilityService.instance,
    ): Result {
        val svc = service ?: return Result("", null, "service_off")
        val packageName = runCatching { svc.rootInActiveWindow?.packageName?.toString() }
            .onFailure { Log.w(TAG, "package read failed", it) }
            .getOrNull()

        val texts = mutableListOf<String>()
        val seen = HashSet<String>()
        runCatching {
            svc.rootInActiveWindow?.let { root ->
                svc.traverseTree(
                    root = root,
                    filter = { node, _ ->
                        !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
                    },
                    cap = MAX_TEXTS,
                    emit = { node, _, _ ->
                        val text = (node.text?.toString() ?: node.contentDescription?.toString())?.trim()
                        if (!text.isNullOrBlank() && seen.add(text)) texts.add(text)
                    },
                )
            }
        }.onFailure { Log.w(TAG, "screen text capture failed", it) }

        val pngBytes = runCatching {
            when (val shot = svc.captureScreenshot(0)) {
                is RikkaAccessibilityService.ScreenshotOutcome.Success -> ByteArrayOutputStream().use { out ->
                    shot.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }

                is RikkaAccessibilityService.ScreenshotOutcome.Failure -> null
            }
        }
            .onFailure { Log.w(TAG, "screenshot capture failed", it) }
            .getOrNull()

        val summary = buildSummary(texts)
        return Result(
            summary = summary,
            pngBytes = pngBytes,
            failure = if (summary.isBlank() && pngBytes == null) "empty" else null,
            packageName = packageName,
        )
    }

    /** Trimmed join with a hard character cap; pure, unit-tested. */
    internal fun buildSummary(texts: List<String>): String {
        val out = StringBuilder()
        for (raw in texts) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            if (out.length + text.length + 1 > MAX_TEXT_CHARS) {
                val room = MAX_TEXT_CHARS - out.length - 1
                if (room > 20) {
                    out.append('\n').append(text.take(room))
                }
                break
            }
            if (out.isNotEmpty()) out.append('\n')
            out.append(text)
        }
        return out.toString()
    }
}
