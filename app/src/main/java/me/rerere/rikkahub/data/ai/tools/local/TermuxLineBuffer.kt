package me.rerere.rikkahub.data.ai.tools.local

/**
 * 2026-10-29 P2 - the line a session has typed but not yet submitted.
 *
 * The hardline guard (`HardlineCommandGuard`) is a regex floor over a command *string*, and it was
 * applied to each `termux_session_send` call separately. Typing is streamed, so the floor could be
 * stepped around by splitting one command across two calls: `"rm -r"` is harmless on its own,
 * `"f /"` is harmless on its own, and together they are the exact command the guard exists to
 * refuse. That is not the obfuscation its threat model excludes (`c=rm; $c -rf /`) - it is normal
 * tool use, and the interactive path is precisely where the floor matters most.
 *
 * The fix is to guard what would actually be executed: the accumulated line. This buffer is the
 * mirror of what has been typed since the last Enter. It is deliberately dumb:
 *
 *  - it only tracks literal typed text, because that is all it can know;
 *  - a key that can edit the line (arrows, Tab, Home, Ctrl-A, Backspace…) makes the line UNKNOWN.
 *    It used to clear the buffer instead, which handed the guard LESS than the shell held: type
 *    `rm -rf `, press End, type `/` - the guard saw `/`. An unknown line refuses further text until
 *    it is cleared (C-u / C-c) or submitted (Enter);
 *  - it is bounded, and a line that would exceed the bound is refused rather than truncated
 *    (a truncated guard input is a guard bypass).
 *
 * Known residual: keys alone can still change the line without text (Tab completion, history
 * recall), and Enter then runs a line the guard never saw in full. The floor is a lazy-mistake
 * floor; per-call approval of every send is the boundary.
 *
 * Callers must ask [preview] BEFORE sending and only [commit] after the bytes were actually typed,
 * so a refused line leaves the buffer describing the session truthfully.
 */
internal class TermuxLineBuffer(private val maxChars: Int = DEFAULT_MAX_CHARS) {

    /** What the session's line would be if [text] were typed now. Pure with respect to the buffer. */
    sealed interface Candidate {
        data class Ready(val line: String) : Candidate

        /** The accumulated line would exceed [maxChars]; refuse the send rather than truncate. */
        data object TooLong : Candidate

        /** Keys edited the line, so typing more would extend a line the guard cannot see. */
        data object LineUnknown : Candidate
    }

    private val pending = HashMap<String, String>()
    private val unknown = HashSet<String>()

    @Synchronized
    fun preview(session: String, text: String): Candidate {
        if (text.isNotEmpty() && session in unknown) return Candidate.LineUnknown
        val line = (pending[session] ?: "") + text
        return if (line.length > maxChars) Candidate.TooLong else Candidate.Ready(line)
    }

    /**
     * Record what was actually sent. [submit] mirrors "Enter was pressed": the shell executes the
     * line, so nothing is pending afterwards. Without a submit the line stays open for the next
     * send - and a multi-line paste leaves only the fragment after its last newline, because
     * everything before it was executed.
     */
    @Synchronized
    fun commit(session: String, text: String, submit: Boolean) {
        if (submit) {
            pending.remove(session)
            unknown.remove(session)
            return
        }
        // APPEND, not replace: the line is what has been typed since the last Enter, and a command
        // can arrive in more than two fragments. (Replacing here would keep only the last chunk and
        // hand the guard a shorter string than the shell holds - the same bypass by another route.)
        val accumulated = (pending[session] ?: "") + text
        val open = accumulated.substringAfterLast('\n')
        if (open.isEmpty()) pending.remove(session) else pending[session] = open
    }

    /**
     * Record [keys] that were sent, in order. Enter submits the line; C-c and C-u clear it; any
     * other key may have edited it, so the line becomes unknown.
     */
    @Synchronized
    fun applyKeys(session: String, keys: List<String>) {
        for (key in keys) {
            when (TmuxKeys.effect(key)) {
                TmuxKeys.Effect.SUBMIT, TmuxKeys.Effect.CLEAR -> {
                    pending.remove(session)
                    unknown.remove(session)
                }
                TmuxKeys.Effect.EDIT -> unknown.add(session)
            }
        }
    }

    /** The session's line is known to be empty again (a new or killed session). */
    @Synchronized
    fun invalidate(session: String) {
        pending.remove(session)
        unknown.remove(session)
    }

    @Synchronized
    fun pendingOf(session: String): String = pending[session].orEmpty()

    companion object {
        /**
         * 4 KiB is far beyond a real command line (Linux caps a single argument list far below it
         * in practice) and small enough that the buffer can never grow with a runaway model.
         */
        const val DEFAULT_MAX_CHARS = 4_096
    }
}

/**
 * Process-wide buffer: the tmux session lives in Termux's process, so the line it holds must
 * outlive a single tool factory (which is rebuilt per turn).
 */
internal val termuxLineBuffer = TermuxLineBuffer()

/**
 * The keys `termux_session_send` may pass to `tmux send-keys`.
 *
 * Only NAMED keys. tmux types any argument it does not recognise as a key name as literal text,
 * so `keys: ["rm -rf ~", "Enter"]` ran a command the guard never saw (it only reads `input`); and a
 * lone `;` ends the send-keys command, so `[";", "run-shell", "…"]` ran a tmux command outside the
 * session altogether. A bare character is text and belongs in `input`, where the guard reads it.
 */
internal object TmuxKeys {
    enum class Effect { SUBMIT, CLEAR, EDIT }

    private val NAMED = setOf(
        "Enter", "Escape", "Tab", "BTab", "BSpace", "Space",
        "Up", "Down", "Left", "Right", "Home", "End",
        "PageUp", "PageDown", "PPage", "NPage", "IC", "DC",
        "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12",
    ).mapTo(HashSet()) { it.lowercase() }

    private val MODIFIER = Regex("^((?:[CMS]-)+)(.+)$")

    /** Why [keys] may not be sent, or null when every key is a named key. */
    fun rejection(keys: List<String>): String? {
        val bad = keys.firstOrNull { !isNamedKey(it) } ?: return null
        return "'$bad' is not a key name. Use named keys only (Enter, Escape, Tab, Up, C-c, M-x, F1…); " +
            "put text in `input`."
    }

    private fun isNamedKey(key: String): Boolean {
        if (key.lowercase() in NAMED) return true
        // A modifier on a named key (S-Tab, C-Left) or on one letter/digit (C-c, M-x).
        val match = MODIFIER.find(key) ?: return false
        val base = match.groupValues[2]
        return base.lowercase() in NAMED || (base.length == 1 && base[0].isLetterOrDigit())
    }

    fun effect(key: String): Effect = when (key.lowercase()) {
        "enter", "c-m", "c-j" -> Effect.SUBMIT
        "c-c", "c-u" -> Effect.CLEAR
        else -> Effect.EDIT
    }
}
