package me.rerere.rikkahub.data.ai.tools.local

/**
 * 2026-10-29 P3 - the session's own log, and the escape codes that come with it.
 *
 * A tmux pane is a viewport, not a record. Scrollback past what `capture-pane` returns is gone, so
 * a thirty-minute build that printed the error it eventually died of at minute two could not be
 * inspected afterwards - the model saw the last screenful and nothing else. `pipe-pane` writes
 * everything the session ever printed to a file; these helpers name that file and clean it up.
 *
 * The log is written by Termux, so the path is a Termux path. Nothing here reads the file directly:
 * the app cannot open it (different uid), and all reads go through a `termux_run_command`.
 */
/** 2026-10-29 P3 - one page of a session log. */
internal data class LogSlice(
    val sizeBytes: Long,
    val fromLine: Int,
    val lines: List<String>,
    val hasMore: Boolean,
    /** Lines in the whole log, so the end is one read away. Null from an older script. */
    val totalLines: Int? = null,
    /** The only line on the page was longer than the page and was cut. */
    val lineTruncated: Boolean = false,
)

internal object TermuxSessionLog {

    /** Where session logs live, inside Termux's home. Also the P4 job-record landing zone. */
    const val DIR = "$TERMUX_HOME/.rikkahub/exec"

    /**
     * 5 MiB per session. A chatty build can print hundreds of megabytes; the value is a runaway
     * guard, not a feature. It is enforced lazily on read (rewrite the tail) rather than on write,
     * because `pipe-pane` runs `cat` and nothing in the pipeline can count bytes cheaply.
     */
    const val MAX_BYTES = 5L * 1024 * 1024

    const val TRUNCATION_MARKER = "...[older output dropped from the session log]\n"

    /**
     * A session name is `rk_[<label>_]<8 hex>` (see `TmuxOps.sessionName`), so it is already safe
     * to interpolate into a shell word. The log is named after it because the session is the only
     * identity that survives an app restart - a job id (P4) is an app-side concept.
     */
    fun pathFor(session: String): String = "$DIR/$session.log"

    private val OSC = Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)")
    private val CSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val SHORT = Regex("\u001B[@-_]")

    /**
     * Strip terminal control sequences from a log slice.
     *
     * Order matters: OSC first (its payload may contain characters the CSI pattern would otherwise
     * eat mid-sequence), then CSI, then the two-byte forms. Carriage returns go too - a progress
     * bar redrawn a hundred times collapses to one noisy line otherwise, and nothing is lost that
     * a human reader would want.
     */
    fun stripAnsi(text: String): String = text
        .replace(OSC, "")
        .replace(CSI, "")
        .replace(SHORT, "")
        .replace("\r", "")

    /**
     * The one shell invocation a log read needs: report the file size (or nothing when the file is
     * absent), then the requested line range. One broadcast, and the size doubles as "does this log
     * exist at all" so a missing pipe degrades to a pane read instead of an error.
     */
    fun readCommand(session: String, fromLine: Int, maxLines: Int): String =
        readPathCommand(pathFor(session), fromLine, maxLines)

    /**
     * Same contract for any Termux-side log path. Detached one-shot runs (`background=true`) write
     * their own file, and `exec_job_read` has a job record with that path rather than a session name.
     */
    /**
     * [fromLine] of 0 or less reads the LAST lines: reaching the end of a 50,000-line build log used
     * to take hundreds of paged reads. The header carries the whole log's line count, and a page is
     * capped at [PAGE_MAX_BYTES], so one minified line cannot overflow Termux's result (which it cuts
     * from the front, header first).
     */
    fun readPathCommand(path: String, fromLine: Int, maxLines: Int): String {
        val count = maxLines.coerceAtLeast(1)
        val tail = fromLine <= 0
        val range = if (tail) {
            "tail -n $count \"\$f\" 2>/dev/null"
        } else {
            val to = fromLine + count - 1
            "sed -n '${fromLine},${to}p' \"\$f\" 2>/dev/null"
        }
        // A tail keeps the END of an over-cap page and a forward read its start, so the lines next
        // to the cut are whole on the side that matters; the page's real size tells parseRead a cut
        // happened. `wc -c` prints a count with no filename when fed a redirect; the sentinel keeps
        // the size line distinguishable from content even when the range is empty. awk counts a
        // last line that has no newline, which `wc -l` misses.
        val cut = if (tail) "tail -c $PAGE_MAX_BYTES" else "head -c $PAGE_MAX_BYTES"
        val header = "printf 'RKLOG|%s|%s|%s\\n' \"\$(wc -c < \"\$f\")\" \"\$(awk 'END{print NR}' \"\$f\")\" \"\$($range | wc -c)\"; "
        return "f=${shellWord(path)}; if [ -f \"\$f\" ]; then $header$range | $cut; " +
            "else printf 'RKLOG|missing\\n'; fi"
    }

    const val PAGE_MAX_BYTES = 48_000

    /**
     * Rewrite the log to its last [MAX_BYTES] with a marker, so the cap is honoured on disk too.
     * Rewritten IN PLACE: `pipe-pane` keeps the file open and appends to it, so replacing the file
     * with `mv` left it writing into the deleted one and the log stopped growing for good.
     */
    fun trimCommand(session: String): String {
        val path = pathFor(session)
        val marker = TRUNCATION_MARKER.trimEnd('\n')
        return "f=${shellWord(path)}; if [ -f \"\$f\" ]; then " +
            "printf '%s\\n' '${marker.replace("'", "'\\''")}' > \"\$f.clipped\"; " +
            "tail -c ${MAX_BYTES} \"\$f\" >> \"\$f.clipped\"; cat \"\$f.clipped\" > \"\$f\"; rm -f \"\$f.clipped\"; fi"
    }

    /**
     * Parse [readCommand]'s output: a size sentinel line, then the requested lines.
     *
     * A missing file is `RKLOG|missing` and yields null, which the caller reads as "no log, fall
     * back to the pane". One extra line is always requested so `hasMore` costs nothing extra.
     */
    fun parseRead(stdout: String, fromLine: Int, maxLines: Int): LogSlice? {
        val lines = stdout.split('\n')
        val head = lines.firstOrNull() ?: return null
        if (!head.startsWith("RKLOG|")) return null
        val fields = head.removePrefix("RKLOG|").trim().split('|')
        if (fields[0] == "missing") return null
        val size = fields[0].trim().toLongOrNull() ?: return null
        val total = fields.getOrNull(1)?.trim()?.toIntOrNull()
        // The page's real size: over the cap means the script cut it (at the start for a tail, at
        // the end for a forward read), so the line at the cut is partial.
        val cut = (fields.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L) > PAGE_MAX_BYTES
        val body = lines.drop(1).dropLastWhile { it.isEmpty() }
        if (fromLine <= 0) {
            // A tail read: the page ends at the log's end, and nothing follows it.
            val whole = if (cut && body.size > 1) body.drop(1) else body
            val page = whole.takeLast(maxLines)
            val start = total?.let { (it - page.size + 1).coerceAtLeast(1) } ?: 1
            return LogSlice(
                sizeBytes = size,
                fromLine = start,
                lines = page,
                hasMore = false,
                totalLines = total,
                lineTruncated = cut && body.size <= 1,
            )
        }
        if (cut) {
            // The byte cap ended the page early: more follows whatever the line count says.
            val whole = if (body.size > 1) body.dropLast(1) else body
            return LogSlice(
                sizeBytes = size,
                fromLine = fromLine,
                lines = whole.take(maxLines),
                hasMore = true,
                totalLines = total,
                lineTruncated = body.size <= 1,
            )
        }
        val hasMore = body.size > maxLines
        return LogSlice(
            sizeBytes = size,
            fromLine = fromLine,
            lines = if (hasMore) body.take(maxLines) else body,
            hasMore = hasMore,
            totalLines = total,
        )
    }

    /** Single-quote a path for sh. Session names are already safe; this keeps the invariant local. */
    internal fun shellWord(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
