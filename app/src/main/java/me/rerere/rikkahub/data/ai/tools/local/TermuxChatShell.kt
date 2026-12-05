package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobs
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import java.security.MessageDigest

/**
 * A chat's shell state between `termux_run_command` calls, like one terminal: the folder its last
 * command ended in and what it exported come back for the next. Each call used to be a fresh bash,
 * so `cd proj` then `make` ran make in ~ and the model had to chain everything.
 *
 * Kept in `~/.axon/ctx/<hash of the conversation id>/{cwd,env}`, saved by an EXIT trap so an
 * `exit 3` still saves. A run left running at its timeout (marked `detached`) does not save when it
 * finally ends, so it cannot undo what later calls did. Incognito chats and background runs start
 * fresh and save nothing. Folders idle for 14 days are cleared; deleting a chat clears its own.
 */
internal object TermuxChatShell {
    const val DIR = "$TERMUX_HOME/.axon/ctx"

    fun dirFor(conversationId: String, baseDir: String = DIR): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(conversationId.toByteArray(Charsets.UTF_8))
        return "$baseDir/" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Variables that describe this shell, not the chat's setup, as a bash `case` pattern. Axon's
     * own are named one by one: a pattern like `AXON_*` also swallowed a user's `AXON_PROBE`.
     * Wave 5: nor where home, the prefix and temp are, or what runs at a shell's, a library's, git's,
     * node's or python's start (HOME, PREFIX, TMPDIR, BASH_ENV, ENV, LD_PRELOAD, LD_LIBRARY_PATH,
     * PROMPT_COMMAND, GIT_SSH_COMMAND, NODE_OPTIONS, PYTHONSTARTUP): one call's export must not
     * point the next call's `~` at $PREFIX/etc or load a file into every later program. PATH stays.
     * Wave 7: nor what a pager, git, `cd` or a script's library path run or load (LESSOPEN, LESSCLOSE,
     * PAGER, GIT_PAGER, GIT_EXTERNAL_DIFF, any GIT_CONFIG_*, CDPATH, PYTHONPATH, PERL5OPT, PERL5LIB,
     * RUBYOPT), so a pure read like `git diff` in a later call runs only itself.
     */
    private const val NOT_KEPT = "PWD|OLDPWD|SHLVL|_|AXON_D|AXON_RUN|AXON_HELPER|AXON_ON_DONE|__axon_*|" +
        "HOME|PREFIX|TMPDIR|BASH_ENV|ENV|LD_PRELOAD|LD_LIBRARY_PATH|PROMPT_COMMAND|GIT_SSH_COMMAND|NODE_OPTIONS|PYTHONSTARTUP|" +
        "LESSOPEN|LESSCLOSE|PAGER|GIT_PAGER|GIT_EXTERNAL_DIFF|GIT_CONFIG_*|CDPATH|PYTHONPATH|PERL5OPT|PERL5LIB|RUBYOPT"

    /**
     * Bash to put before the command. [restoreCwd] is false when the call named its own
     * working_dir, which then wins. Built from bash builtins only (no mkdir after the first call,
     * no cat, grep or mv): on a phone each extra program costs tens of milliseconds a call.
     */
    fun prelude(conversationId: String, restoreCwd: Boolean, baseDir: String = DIR): String {
        val c = TermuxSessionLog.shellWord(dirFor(conversationId, baseDir))
        return "__axon_c=$c; [ -d \"\$__axon_c\" ] || mkdir -p \"\$__axon_c\" 2>/dev/null; " +
            "__axon_save() { [ -n \"\$AXON_D\" ] && [ -e \"\$AXON_D/detached\" ] && return 0; " +
            "printf '%s\n' \"\$PWD\" > \"\$__axon_c/cwd\" 2>/dev/null; " +
            "local __axon_n; for __axon_n in \$(compgen -e); do case \"\$__axon_n\" in $NOT_KEPT) continue;; esac; " +
            "declare -p \"\$__axon_n\"; done > \"\$__axon_c/env\" 2>/dev/null; }; " +
            "trap __axon_save EXIT; " +
            "[ -f \"\$__axon_c/env\" ] && . \"\$__axon_c/env\" 2>/dev/null; " +
            (if (restoreCwd) "[ -f \"\$__axon_c/cwd\" ] && read -r __axon_d < \"\$__axon_c/cwd\" && cd \"\$__axon_d\" 2>/dev/null; " else "")
    }

    /** The state folders of [conversationIds] that may exist: chats that ran a Termux command. */
    fun dirsOf(conversationIds: Collection<String>, jobs: List<ExecJob> = ExecJobs.store?.list().orEmpty()): List<String> =
        conversationIds.filter { id -> jobs.any { it.conversationId == id && it.surface == ExecSurface.TERMUX_ONESHOT } }
            .map { dirFor(it) }

    /** Clear deleted chats' shell state (it can hold what they exported). */
    suspend fun forget(context: Context, dirs: List<String>) {
        if (dirs.isEmpty() || TermuxIntegration.state(context) != TermuxIntegration.State.READY) return
        runCommandCapture(context, "$TERMUX_BIN/bash", arrayOf("-c", "rm -rf -- \"\$@\"", "axon", *dirs.toTypedArray()), TERMUX_HOME, 8_000L)
    }
}
