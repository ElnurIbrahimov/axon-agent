package me.rerere.rikkahub.data.ai.tools.local

/**
 * Waiting on a Termux session, done inside Termux.
 *
 * The app used to poll: one RUN_COMMAND round trip every 200 ms, up to ten minutes, to learn
 * whether the screen had settled or a pattern appeared. One script now loops in Termux and
 * answers once. It also knows when a typed command has finished: the session's shell runs a
 * prompt hook ([RC_SCRIPT]) that bumps `@axon_seq` and stores the command's exit status in
 * `@axon_ec` each time the prompt returns. Before, "finished" was only known when the shell itself
 * exited, so waiting for `make` always ran out the clock.
 */
internal object TermuxSessionWait {
    const val RC_PATH = "$TERMUX_HOME/.axon/session-v1.rc"

    /**
     * The session shell's start-up file: what a login shell reads (Termux's `etc/profile`, which
     * runs `profile.d` and the bashrc files, then the first of `~/.bash_profile`, `~/.bash_login`,
     * `~/.profile`), as sessions did before the hook, then the prompt hook. The hook keeps `$?`
     * for whatever else runs at the prompt.
     */
    const val RC_SCRIPT =
        "if [ -f \"\$PREFIX/etc/profile\" ]; then . \"\$PREFIX/etc/profile\"; else " +
            "[ -f \"\$PREFIX/etc/bash.bashrc\" ] && . \"\$PREFIX/etc/bash.bashrc\"; [ -f \"\$HOME/.bashrc\" ] && . \"\$HOME/.bashrc\"; fi\n" +
            "for __axon_f in \"\$HOME/.bash_profile\" \"\$HOME/.bash_login\" \"\$HOME/.profile\"; do " +
            "[ -f \"\$__axon_f\" ] && { . \"\$__axon_f\"; break; }; done; unset __axon_f\n" +
            "__axon_pc() { local ec=\$?; __axon_seq=\$((\${__axon_seq:-0} + 1)); " +
            "tmux set-option -p -t \"\$TMUX_PANE\" @axon_ec \"\$ec\" \\; set-option -p -t \"\$TMUX_PANE\" @axon_seq \"\$__axon_seq\" 2>/dev/null; " +
            "return \$ec; }\n" +
            "PROMPT_COMMAND=\"__axon_pc\${PROMPT_COMMAND:+;\$PROMPT_COMMAND}\"\n"

    /** Writes [RC_SCRIPT] where the session shell reads it (idempotent; `$1` is the content). */
    const val WRITE_RC_SCRIPT = "mkdir -p \"\$(dirname '$RC_PATH')\" && printf '%s' \"\$1\" > '$RC_PATH'"

    /**
     * The shell a session runs: interactive bash with the prompt hook; or, when the user chose
     * another shell (`~/.termux/shell`, zsh or fish), that one as a login shell, without exit codes.
     */
    const val SESSION_SHELL = "s=\"\$HOME/.termux/shell\"; r=; [ -e \"\$s\" ] && r=\$(readlink -f \"\$s\"); " +
        "case \"\${r##*/}\" in ''|bash) exec bash --rcfile $RC_PATH -i ;; *) exec \"\$r\" -l ;; esac"

    enum class Mode(val wire: String) { SETTLE("settle"), EXIT("exit") }

    /** Kept in step with TermuxSessionTool's status marker. */
    const val STATUS_MARKER_TEXT = "RKSTATUS|"

    /**
     * `$1` tmux, `$2` session, `$3` lines, `$4` timeout seconds, `$5` mode, `$6` pattern (may be
     * empty), `$7` prompt sequence before the input (may be empty), `$8` `i` to ignore case, `$9`
     * the pattern as given, matched as plain text when it is not a valid regex. Prints the screen,
     * then the status line, then `RKREASON=<exited|prompt|matched|settled|timeout|gone>`.
     * The pattern is matched against the whole screen at once (`grep -z`), as the app's regex did:
     * `$` is the end of the screen, not of any line.
     */
    const val SCRIPT =
        "t=\"\$1\"; s=\"\$2\"; n=\"\$3\"; mode=\"\$5\"; pat=\"\$6\"; seq0=\"\$7\"; ci=; [ \"\$8\" = i ] && ci=-i; lit=\"\$9\"; " +
            "end=\$(( \$(date +%s) + \$4 )); prev=; same=0; reason=timeout; " +
            "while :; do " +
            "st=\$(\"\$t\" display-message -p -t \"\$s\" '#{pane_dead}|#{@axon_seq}|#{@axon_ec}' 2>/dev/null) || { reason=gone; break; }; " +
            "dead=\${st%%|*}; rest=\${st#*|}; seq=\${rest%%|*}; " +
            "[ \"\$dead\" = 1 ] && { reason=exited; break; }; " +
            "if [ -n \"\$seq0\" ] && [ -n \"\$seq\" ] && [ \"\$seq\" != \"\$seq0\" ]; then reason=prompt; break; fi; " +
            "scr=\$(\"\$t\" capture-pane -p -t \"\$s\" -S \"-\$n\" 2>/dev/null); " +
            "if [ -n \"\$pat\" ]; then " +
            "{ printf '%s' \"\$scr\" | grep -zEq \$ci -- \"\$pat\" 2>/dev/null || printf '%s' \"\$scr\" | grep -zFq \$ci -- \"\$lit\"; } && { reason=matched; break; }; fi; " +
            "if [ \"\$mode\" = settle ]; then h=\$(printf '%s' \"\$scr\" | cksum); " +
            "if [ \"\$h\" = \"\$prev\" ]; then same=\$((same + 1)); [ \$same -ge 3 ] && { reason=settled; break; }; else same=0; prev=\$h; fi; fi; " +
            "[ \$(date +%s) -ge \$end ] && break; " +
            "sleep 0.25; done; " +
            "[ \"\$reason\" = gone ] && { echo RKREASON=gone; exit 0; }; " +
            "\"\$t\" capture-pane -p -t \"\$s\" -S \"-\$n\" 2>/dev/null; " +
            "\"\$t\" display-message -p -t \"\$s\" '${STATUS_MARKER_TEXT}#{pane_dead}|#{pane_dead_status}|#{pane_current_command}|#{@axon_seq}|#{@axon_ec}' 2>/dev/null; " +
            "echo \"RKREASON=\$reason\""

    fun args(tmux: String, session: String, lines: Int, timeoutS: Long, mode: Mode, pattern: String?, seq0: Long?): List<String> {
        val (ere, ignoreCase) = grepPattern(pattern.orEmpty())
        return listOf(
            tmux, session, lines.toString(), timeoutS.toString(), mode.wire, ere, seq0?.toString().orEmpty(),
            if (ignoreCase) "i" else "", pattern.orEmpty(),
        )
    }

    /**
     * A `wait_for` pattern written for the app's (Java) regex, as GNU `grep -E` reads it: a leading
     * `(?i)` becomes ignore-case, and `\d`/`\D` (unknown to grep) become digit classes. `\w`,
     * `\s` and `\b` grep knows already.
     */
    fun grepPattern(pattern: String): Pair<String, Boolean> {
        val ignoreCase = pattern.startsWith("(?i)")
        val body = pattern.removePrefix("(?i)").replace("\\d", "[0-9]").replace("\\D", "[^0-9]")
        return body to ignoreCase
    }

    /** The wait's outcome: why it stopped, the screen, and what the pane reported. */
    data class Outcome(val reason: String, val screen: String, val status: PaneStatus)

    /** Parse [SCRIPT]'s output. Null when it carries no reason line (the script never finished). */
    fun parse(stdout: String): Outcome? {
        val lines = stdout.trimEnd('\n').split('\n')
        val reasonIdx = lines.indexOfLast { it.startsWith("RKREASON=") }
        if (reasonIdx < 0) return null
        val reason = lines[reasonIdx].removePrefix("RKREASON=").trim()
        val (screen, status) = splitCaptureAndStatus(lines.subList(0, reasonIdx).joinToString("\n"))
        return Outcome(reason, screen, status)
    }

    /** What the session tools report for an outcome: the pane's own reason tag and exit code. */
    fun asCapture(outcome: Outcome): CaptureResult.Success = when (outcome.reason) {
        // The shell itself ended: tmux's dead-pane status is the exit code.
        "exited" -> CaptureResult.Success(outcome.screen, "EXITED", outcome.status.exitCode)
        // The prompt came back: the command finished, with the status the prompt hook stored.
        "prompt" -> CaptureResult.Success(outcome.screen, "EXITED", outcome.status.promptExitCode)
        "matched" -> CaptureResult.Success(outcome.screen, "MATCHED", null)
        "settled" -> CaptureResult.Success(outcome.screen, "SETTLED", null)
        else -> CaptureResult.Success(outcome.screen, "TIMEOUT", null)
    }
}
