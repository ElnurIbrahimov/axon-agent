package me.rerere.rikkahub.room

/**
 * Who may appear at the start of a line in a room member's reply.
 *
 * @param self the member writing.
 * @param others every other member's name.
 * @param owner the human's name.
 */
data class RoomSpeakerCutSpec(
    val self: String,
    val others: List<String>,
    val owner: String,
    /**
     * Whether a line opening with a colleague's or the owner's label ends the reply. Off for the
     * lead's summary, which legitimately lists "Rex: …" lines. Invented `<msg>` turns are cut
     * regardless.
     */
    val cutColleagueLabels: Boolean = true,
)

/**
 * Stops a room member from writing as someone else.
 *
 * Models that see a group transcript like to continue it: after their own answer they start a
 * line "Rex: …" or open `<msg from="Sam">` and invent the next turn. Providers give no portable
 * way to stop that (the Responses API has no `stop`, reasoning models reject it, and a literal
 * stop string cannot say "a roster name at the start of a line"), so the cut runs on the stream.
 *
 *  - At the very start of the reply, the member's OWN label (`[Rex]`, `Rex:`, `**Rex:**`,
 *    `<msg from="Rex">`) is stripped and the reply continues.
 *  - Anywhere: `<msg from=` or `</msg>` ends the reply there.
 *  - At the start of a PLAIN line (no bullet, quote, heading or bold in front): another member's
 *    or the owner's label (`[Juno]`, `Juno:`), the member's own label after the start, or
 *    `User:` / `Human:` / `Assistant:` ends the reply there. A formatted line ("**Rex:** 10am",
 *    "- Rex: …") is the member quoting a colleague, which is fine.
 *  - Inside a fenced code block nothing is cut.
 *
 * Text at a line start is held back only until it can no longer be such a label (a few
 * characters), so streaming stays smooth. One instance per stream; not thread-safe.
 */
class RoomSpeakerCut(private val spec: RoomSpeakerCutSpec) {

    private val selfKey = key(spec.self)
    // First names count too ("Leonie: …" for Leonie Whitfield). One a colleague shares with this
    // member is read as this member's own.
    private val selfKeys = listOf(selfKey, firstName(spec.self)).filter { it.isNotEmpty() }.distinct()
    private val otherKeys = (spec.others + spec.owner).flatMap { listOf(key(it), firstName(it)) }
        .filter { it.isNotEmpty() && it !in selfKeys }
        .distinct()
    // Long enough to see a whole `<msg from="Name">` tag before deciding.
    private val limit = maxOf(MIN_HOLD, (spec.others + spec.owner + spec.self).maxOfOrNull { it.length + TAG_EXTRA } ?: 0)

    private val buffer = StringBuilder()
    private var atLineStart = true
    private var atOutputStart = true
    private var inFence = false

    /** True once the reply was cut; everything fed afterwards is dropped. */
    var cut: Boolean = false
        private set

    /** Feed a text delta; returns the text that is safe to show now (possibly empty). */
    fun feed(delta: String): String {
        if (cut) return ""
        buffer.append(delta)
        return drain(final = false)
    }

    /** End of a text run (or of the reply): releases anything still held back. */
    fun flush(): String {
        if (cut) return ""
        return drain(final = true)
    }

    private fun drain(final: Boolean): String {
        val out = StringBuilder()
        while (buffer.isNotEmpty() && !cut) {
            val newline = buffer.indexOf("\n")
            val lineEnd = if (newline >= 0) newline else buffer.length
            if (atLineStart) {
                val probe = buffer.substring(0, lineEnd)
                if (probe.trimStart().startsWith("```")) {
                    inFence = !inFence
                } else if (!inFence) {
                    when (val verdict = judgeLineStart(probe, complete = newline >= 0 || final)) {
                        Verdict.Wait -> return out.toString()
                        Verdict.Cut -> {
                            cut = true
                            buffer.setLength(0)
                            return out.toString()
                        }
                        is Verdict.Strip -> buffer.delete(0, verdict.length)
                        Verdict.Keep -> Unit
                    }
                }
                atLineStart = false
                atOutputStart = false
                continue
            }
            val segmentEnd = if (newline >= 0) newline + 1 else buffer.length
            val tag = if (inFence) -1 else buffer.indexOf("<")
            if (tag in 0 until segmentEnd) {
                out.append(buffer, 0, tag)
                buffer.delete(0, tag)
                val low = buffer.substring(0, minOf(buffer.length, TAG_PROBE)).lowercase()
                if (CUT_TAGS.any { low.startsWith(it) }) {
                    cut = true
                    buffer.setLength(0)
                    return out.toString()
                }
                if (!final && CUT_TAGS.any { it.startsWith(low) }) return out.toString()
                out.append('<')
                buffer.delete(0, 1)
                continue
            }
            out.append(buffer, 0, segmentEnd)
            buffer.delete(0, segmentEnd)
            if (newline >= 0) atLineStart = true
        }
        return out.toString()
    }

    private sealed interface Verdict {
        data object Wait : Verdict
        data object Cut : Verdict
        data object Keep : Verdict
        data class Strip(val length: Int) : Verdict
    }

    private fun judgeLineStart(probe: String, complete: Boolean): Verdict {
        val body = probe.trimStart { it in DECORATION }
        val lead = probe.length - body.length
        val low = body.lowercase()
        val own = selfKeys.flatMap(::labels) + "<msg from=\"$selfKey\">"
        if (atOutputStart) {
            own.firstOrNull { low.startsWith(it) }?.let { label ->
                var end = lead + label.length
                while (end < probe.length && probe[end] in DECORATION) end++
                return Verdict.Strip(end)
            }
            // Still possibly the member's own label or tag (`<msg from="Ju` …): wait for it
            // before anything can read it as someone else's.
            if (!complete && probe.length < limit && own.any { it.startsWith(low) }) return Verdict.Wait
        }
        // A bullet, quote, heading or bold in front: the member is quoting, not impersonating.
        val formatted = probe.substring(0, lead).any { it in FORMATTING }
        val labelCuts = spec.cutColleagueLabels && !formatted
        val cutters = buildList {
            if (labelCuts) {
                otherKeys.forEach { addAll(labels(it)) }
                if (!atOutputStart) selfKeys.forEach { addAll(labels(it)) }
                addAll(ROLE_LABELS)
            }
            addAll(CUT_TAGS)
        }
        if (cutters.any { low.startsWith(it) }) return Verdict.Cut
        val undecided = !complete && probe.length < limit &&
            ((if (atOutputStart) own else emptyList()) + cutters).any { it.startsWith(low) }
        return if (undecided) Verdict.Wait else Verdict.Keep
    }

    private fun labels(name: String): List<String> =
        if (name.isEmpty()) emptyList() else listOf("[$name]", "$name:", "$name：", "$name :")

    private fun key(name: String): String = name.trim().lowercase()

    /** The first word of a name of several words; blank for a one-word name. */
    private fun firstName(name: String): String =
        key(name).split(WHITESPACE).takeIf { it.size > 1 }?.first().orEmpty()

    private companion object {
        const val MIN_HOLD = 12
        const val TAG_PROBE = 12
        const val TAG_EXTRA = 14
        const val DECORATION = "*_> \t#"
        const val FORMATTING = "*_>#"
        val CUT_TAGS = listOf("<msg from=", "</msg>")
        val ROLE_LABELS = listOf("user:", "human:", "assistant:")
        val WHITESPACE = Regex("\\s+")
    }
}
