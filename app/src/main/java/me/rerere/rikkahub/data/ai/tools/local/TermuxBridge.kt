package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/**
 * The fast path to Termux (Settings -> Termux -> Fast bridge, off by default): commands go to
 * axon-bridge, a small helper Axon installs into Termux and starts once per process, instead of one
 * RUN_COMMAND intent each. About 10-50 ms a call instead of hundreds, output streamed, no 100K cap.
 * RUN_COMMAND stays the fallback: when the helper cannot be installed, started or reached, a call
 * goes the old way, and a failed start is not retried for a minute.
 *
 * The helper binary ships in the APK (libaxonbridge.so); when Termux's copy differs it is written
 * to ~/.axon/bin through the checked file writer. A fresh port and token are made for each start
 * and reach the helper on stdin only.
 */
internal object TermuxBridge {
    private const val TAG = "AxonBridge"
    const val BIN = "$TERMUX_HOME/.axon/bin/axon-bridge"
    private const val RETRY_AFTER_MS = 60_000L
    private const val INTERNAL_BUDGET = 8 * 1024 * 1024
    private const val SIGTERM = 15
    private const val SIGKILL = 9

    /** Prints the installed helper's SHA-256, nothing when there is none. */
    private const val INSTALLED_SHA_SCRIPT = "f=\"\$1\"; [ -f \"\$f\" ] && sha256sum \"\$f\" | cut -c1-64; true"

    /**
     * Runs the caller's argv (`$@`) and records its exit status in the run folder, so a run whose
     * helper died still leaves its end for the reconciler.
     */
    const val RUN_WRAP = "\"\$@\"; ec=\$?; [ -e \"\$AXON_D/exit\" ] || echo \"\$ec\" > \"\$AXON_D/exit\"; " +
        // The helper that started it is gone (replaced after an Axon restart, killed): nobody else
        // will say this run ended, so say it here.
        "if [ -n \"\$AXON_ON_DONE\" ] && ! kill -0 \"\$AXON_HELPER\" 2>/dev/null; then eval \"\$AXON_ON_DONE\"; fi; exit \$ec"

    private val mutex = Mutex()

    @Volatile
    private var client: TermuxBridgeClient? = null

    @Volatile
    private var retryAtMs = 0L

    /**
     * The helper last started, until Axon is connected to it. Termux can take several seconds to
     * start a background task; a helper that answers only after the first call gave up is picked
     * up by the next call instead of being replaced by yet another one.
     */
    private class Pending(val port: Int, val token: ByteArray, val sha: String, val atMs: Long)

    @Volatile
    private var pending: Pending? = null

    private const val PENDING_MS = 3 * 60_000L
    private const val FIRST_WAIT_ATTEMPTS = 80 // 8 s

    /** Why the last start failed, for the settings row; null when up or never tried. */
    @Volatile
    var lastProblem: String? = null
        private set

    val isConnected: Boolean get() = client?.isOpen == true

    /** A connected client, starting the helper if needed; null means use RUN_COMMAND. */
    suspend fun connected(ctx: Context): TermuxBridgeClient? {
        if (!TermuxRuntime.fastBridge) return null
        client?.takeIf { it.isOpen }?.let { return it }
        return mutex.withLock {
            client?.takeIf { it.isOpen }?.let { return@withLock it }
            // A helper started earlier may be up by now.
            pending?.let { p ->
                if (System.currentTimeMillis() - p.atMs < PENDING_MS) {
                    attach(p, attempts = 1)?.let { c ->
                        client = c
                        lastProblem = null
                        retryAtMs = 0L
                        return@withLock c
                    }
                } else {
                    pending = null
                }
            }
            // Callers queued behind a failed start do not each start again.
            if (System.currentTimeMillis() < retryAtMs) return@withLock null
            val started = try {
                start(ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "bridge start failed", e)
                lastProblem = e.message ?: e::class.java.simpleName
                null
            }
            if (started == null) retryAtMs = System.currentTimeMillis() + RETRY_AFTER_MS
            else { lastProblem = null; retryAtMs = 0L }
            client = started
            started
        }
    }

    /** Drop the connection (the setting was turned off, or a test). The helper idles out. */
    fun disconnect() {
        client?.close()
        client = null
        retryAtMs = 0L
    }

    private fun packagedBinary(ctx: Context): ByteArray? {
        val f = File(ctx.applicationInfo.nativeLibraryDir ?: return null, "libaxonbridge.so")
        return if (f.isFile) f.readBytes() else null
    }

    /** Termux calls that must not use the bridge they are setting up. */
    private fun direct(ctx: Context): TermuxScriptRunner = { script, args ->
        runCommandCapture(ctx, "$TERMUX_BIN/bash", arrayOf("-c", script, "axon", *args.toTypedArray()), TERMUX_HOME, viaBridge = false)
    }

    private suspend fun start(ctx: Context): TermuxBridgeClient? {
        if (TermuxIntegration.state(ctx) != TermuxIntegration.State.READY) {
            lastProblem = "termux_not_ready"
            return null
        }
        val binary = packagedBinary(ctx) ?: run {
            lastProblem = "helper_not_in_apk"
            return null
        }
        val sha = TermuxFiles.sha256Hex(binary)
        val run = direct(ctx)
        val installed = (run(INSTALLED_SHA_SCRIPT, listOf(BIN)) as? CaptureResult.Success)?.stdout?.trim()
        if (installed != sha) {
            when (val written = writeTermuxBytes(run, BIN, binary, append = false)) {
                is FileTransfer.Written -> Unit
                else -> {
                    lastProblem = "install_failed: $written"
                    return null
                }
            }
            run("chmod 700 \"\$1\"", listOf(BIN))
        }
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val port = 20_000 + SecureRandom().nextInt(40_000)
        startTermuxBackground(ctx, BIN, "$port ${token.joinToString("") { "%02x".format(it) }}\n")
        val p = Pending(port, token, sha, System.currentTimeMillis())
        pending = p
        return attach(p, FIRST_WAIT_ATTEMPTS) ?: run {
            if (pending != null) lastProblem = "helper_slow_to_start"
            null
        }
    }

    /** Connect to the helper [p] describes, trying [attempts] times 100 ms apart. */
    private suspend fun attach(p: Pending, attempts: Int): TermuxBridgeClient? {
        repeat(attempts) { i ->
            try {
                val c = TermuxBridgeClient.connect(p.port, p.token)
                if (c.hello.binarySha != p.sha) Log.w(TAG, "helper reports ${c.hello.binarySha}, packaged ${p.sha}")
                Log.i(TAG, "bridge up on ${p.port}")
                pending = null
                return c
            } catch (e: BridgeAuthException) {
                // Something else answered on that port: never talk to it.
                pending = null
                lastProblem = "port_taken"
                return null
            } catch (e: IOException) {
                if (i < attempts - 1) delay(100)
            }
        }
        return null
    }

    /** For the settings row: connected, waiting for a helper that is starting, or why not. */
    fun status(): String = when {
        isConnected -> "connected"
        pending != null -> "starting"
        else -> lastProblem ?: "idle"
    }

    /**
     * Run through the bridge. Null when the bridge is off or not reachable before anything was
     * sent, so the caller can use RUN_COMMAND; once the command was sent it is never re-run.
     */
    suspend fun capture(
        ctx: Context,
        executable: String,
        arguments: Array<String>,
        workingDir: String,
        timeoutMs: Long,
        runId: String,
        killOnTimeout: Boolean,
        keep: Pair<Int, Int>?,
        onDetachedEnd: String? = null,
        onOutput: ((String) -> Unit)? = null,
    ): CaptureResult? {
        val c = connected(ctx) ?: return null
        val result = runOn(
            c, executable, arguments, workingDir, timeoutMs, runId, killOnTimeout, keep,
            onDetachedEnd = onDetachedEnd, onOutput = onOutput,
        ) { killTermuxRun(ctx, it) }
        val dropped = (result == null && !c.isOpen) || (result is CaptureResult.OtherError && result.message.startsWith("bridge_lost"))
        // Only this connection: a newer one made meanwhile stays.
        if (dropped && client === c) client = null
        return result
    }

    /**
     * One run on [c]. Null when nothing ran (not sent, or the helper refused it before starting:
     * full, out of files), so RUN_COMMAND can take it. [killFallback] ends the run another way when
     * the connection is gone by the time it must be stopped.
     */
    internal suspend fun runOn(
        c: TermuxBridgeClient,
        executable: String,
        arguments: Array<String>,
        workingDir: String,
        timeoutMs: Long,
        runId: String,
        killOnTimeout: Boolean,
        keep: Pair<Int, Int>?,
        shell: String = "$TERMUX_BIN/bash",
        /** Runs (with `$ec`) when the run ends after it was detached: the job's finish signal. */
        onDetachedEnd: String? = null,
        /** The output so far, both streams as they came, for the card while it runs. */
        onOutput: ((String) -> Unit)? = null,
        killFallback: suspend (runId: String) -> Unit,
    ): CaptureResult? {
        val argv = listOf(shell, "-c", RUN_WRAP, "axon", executable) + arguments
        val live = onOutput?.let { LiveTail(emit = it) }
        val events = try {
            c.exec(runId, workingDir, onDone = onDetachedEnd.orEmpty(), ephemeral = keep == null, argv = argv)
        } catch (e: IOException) {
            Log.w(TAG, "bridge send failed; using RUN_COMMAND", e)
            return null
        }
        val out = HeadTail(keep?.first ?: INTERNAL_BUDGET)
        val err = HeadTail(keep?.second ?: INTERNAL_BUDGET)
        var exit: Int? = null
        var started = false
        try {
            val ended = withTimeoutOrNull(timeoutMs) {
                for (e in events) {
                    when (e) {
                        is TermuxBridgeClient.Event.Started -> started = true
                        is TermuxBridgeClient.Event.Out -> {
                            out.add(e.bytes)
                            live?.add(e.bytes)
                        }
                        is TermuxBridgeClient.Event.Err -> {
                            err.add(e.bytes)
                            live?.add(e.bytes)
                        }
                        is TermuxBridgeClient.Event.Exit -> exit = e.code
                        is TermuxBridgeClient.Event.Error -> return@withTimeoutOrNull e.message
                        else -> Unit
                    }
                }
                ""
            }
            live?.flush()
            if (ended == null) {
                withContext(NonCancellable) {
                    if (killOnTimeout) stop(c, runId, events, killFallback) else c.detach(runId)
                }
                return CaptureResult.Timeout
            }
            if (ended.isNotEmpty()) {
                if (ended == "workdir_missing") return CaptureResult.OtherError("working_dir does not exist: $workingDir")
                // Refused before it started: nothing ran.
                if (!started) {
                    Log.w(TAG, "bridge refused $runId ($ended); using RUN_COMMAND")
                    return null
                }
                return CaptureResult.OtherError("bridge: $ended")
            }
        } catch (e: BridgeLostException) {
            return lost(runId)
        } catch (e: CancellationException) {
            // A Stop stops the command too, the whole group.
            withContext(NonCancellable) { stop(c, runId, events, killFallback) }
            throw e
        }
        val code = exit ?: return lost(runId)
        return CaptureResult.Success(
            stdout = out.text(),
            stderr = err.text(),
            exitCode = code,
            fullStdoutBytes = if (keep != null) out.total else null,
            fullStderrBytes = if (keep != null) err.total else null,
        )
    }

    private fun lost(runId: String): CaptureResult {
        return CaptureResult.OtherError(
            "bridge_lost: the connection to the Termux helper dropped after the command was sent; " +
                "it may still be running as run $runId (exec_job_read / exec_job_stop). It was not re-run.",
        )
    }

    /** TERM to the group, two seconds to end, then KILL; RUN_COMMAND's kill if the bridge is gone. */
    private suspend fun stop(
        c: TermuxBridgeClient,
        runId: String,
        events: ReceiveChannel<TermuxBridgeClient.Event>,
        killFallback: suspend (String) -> Unit,
    ) {
        if (!c.isOpen) {
            killFallback(runId)
            return
        }
        c.signal(runId, SIGTERM)
        val ended = withTimeoutOrNull(2_000) {
            try {
                for (e in events) if (e is TermuxBridgeClient.Event.Exit) return@withTimeoutOrNull true
            } catch (e: BridgeLostException) {
                return@withTimeoutOrNull false
            }
            true
        }
        if (ended != true) {
            if (c.isOpen) c.signal(runId, SIGKILL) else killFallback(runId)
        }
    }
}

/**
 * A stream's start and end within [budget] bytes (a quarter for the start), with its full size,
 * shown with the same omission line the RUN_COMMAND path uses.
 */
internal class HeadTail(budget: Int) {
    private val headCap = budget / 4
    private val tailCap = budget - headCap
    private val head = ByteArrayOutputStream()
    private val ring = ByteArray(tailCap)
    private var ringPos = 0
    private var ringFilled = 0

    var total = 0L
        private set

    fun add(bytes: ByteArray) {
        total += bytes.size
        var off = 0
        if (head.size() < headCap) {
            val n = minOf(headCap - head.size(), bytes.size)
            head.write(bytes, 0, n)
            off = n
        }
        var len = bytes.size - off
        if (len <= 0 || tailCap == 0) return
        if (len > tailCap) {
            off += len - tailCap
            len = tailCap
        }
        val first = minOf(len, tailCap - ringPos)
        System.arraycopy(bytes, off, ring, ringPos, first)
        if (len > first) System.arraycopy(bytes, off + first, ring, 0, len - first)
        ringPos = (ringPos + len) % tailCap
        ringFilled = minOf(tailCap, ringFilled + len)
    }

    private fun tailBytes(): ByteArray =
        if (ringFilled < tailCap) ring.copyOfRange(0, ringFilled)
        else ring.copyOfRange(ringPos, tailCap) + ring.copyOfRange(0, ringPos)

    fun text(): String {
        val h = head.toByteArray()
        val t = tailBytes()
        val omitted = total - h.size - t.size
        if (omitted <= 0) return String(h + t, Charsets.UTF_8)
        return TermuxRuns.healCut(String(h, Charsets.UTF_8) + "\n…[$omitted bytes omitted]…\n" + String(t, Charsets.UTF_8))
    }
}
