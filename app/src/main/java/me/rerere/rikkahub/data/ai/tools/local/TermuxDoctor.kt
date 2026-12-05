package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent

/**
 * What the Doctor checks about Termux beyond "installed" and "permission granted": the build
 * (the Google Play one cannot take commands from other apps), a real round trip that reports the
 * Termux version and which of the commands Axon calls are missing, and Android's child-process
 * limit, which kills long background jobs.
 */
internal object TermuxDoctor {
    /** Every command Axon's Termux features call, and the Termux package that ships it. */
    val NEEDED: Map<String, String> = linkedMapOf(
        "tmux" to "tmux",
        "am" to "termux-am",
        "base64" to "coreutils",
        "sha256sum" to "coreutils",
        "awk" to "gawk",
        "find" to "findutils",
        "termux-wake-lock" to "termux-tools",
    )

    private const val DONE = "RKSMOKE_DONE"

    val SMOKE_SCRIPT: String =
        "echo \"RKSMOKE|\${TERMUX_APK_RELEASE:-}|\${TERMUX_VERSION:-}\"; " +
            "for c in ${NEEDED.keys.joinToString(" ")}; do command -v \"\$c\" >/dev/null 2>&1 || echo \"missing=\$c\"; done; " +
            "echo $DONE"

    data class Smoke(val release: String?, val version: String?, val missing: List<String>) {
        /** One `pkg install` line for everything missing; null when nothing is. */
        val installCommand: String?
            get() = missing.mapNotNull { NEEDED[it] }.distinct().takeIf { it.isNotEmpty() }
                ?.joinToString(" ", prefix = "pkg install -y ")

        /** "0.118.3 (F-Droid)", or whichever half is known; null when neither is. */
        val label: String?
            get() {
                val source = when (release) {
                    "F_DROID" -> "F-Droid"
                    "GITHUB" -> "GitHub"
                    "GOOGLE_PLAY_STORE" -> "Google Play"
                    null -> null
                    else -> release
                }
                return when {
                    version != null && source != null -> "$version ($source)"
                    else -> version ?: source
                }
            }
    }

    /** Parse [SMOKE_SCRIPT]'s output; null when it did not run to the end. */
    fun parseSmoke(stdout: String): Smoke? {
        if (DONE !in stdout) return null
        val lines = stdout.lineSequence().map { it.trim() }.toList()
        val head = lines.firstOrNull { it.startsWith("RKSMOKE|") }?.split('|')
        return Smoke(
            release = head?.getOrNull(1)?.takeIf { it.isNotBlank() },
            version = head?.getOrNull(2)?.takeIf { it.isNotBlank() },
            missing = lines.filter { it.startsWith("missing=") }.map { it.removePrefix("missing=") },
        )
    }

    sealed interface SmokeResult {
        data class Answered(val smoke: Smoke) : SmokeResult
        data class Failed(val why: TermuxIntegration.VerifyResult) : SmokeResult
    }

    /** One round trip through RUN_COMMAND. A pass also marks Termux verified. */
    suspend fun smoke(ctx: Context, timeoutMs: Long): SmokeResult {
        val res = runCommandCapture(ctx, "$TERMUX_BIN/bash", arrayOf("-c", SMOKE_SCRIPT), TERMUX_HOME, timeoutMs, viaBridge = false)
        val smoke = (res as? CaptureResult.Success)?.stdout?.let(::parseSmoke)
        if (smoke != null) {
            TermuxIntegration.markVerifiedOk()
            return SmokeResult.Answered(smoke)
        }
        val why = TermuxIntegration.verifyResultOf(res)
        return SmokeResult.Failed(if (why == TermuxIntegration.VerifyResult.Ok) TermuxIntegration.VerifyResult.UnexpectedOutput("") else why)
    }

    /** The Play build is published with a `googleplay.` version name and has no RUN_COMMAND. */
    fun isPlayBuild(versionName: String?): Boolean = versionName?.startsWith("googleplay.") == true

    /** Whether this Termux has the service Axon sends commands to. */
    fun hasRunCommandService(ctx: Context): Boolean = try {
        ctx.packageManager.resolveService(
            Intent().setClassName("com.termux", "com.termux.app.RunCommandService"),
            0,
        ) != null
    } catch (e: Exception) {
        android.util.Log.w("TermuxDoctor", "resolveService failed", e)
        false
    }

    /** Reads Android's child-process limit; run with shell rights (Shizuku). */
    const val PHANTOM_READ = "settings get global settings_enable_monitor_phantom_procs; " +
        "device_config get activity_manager max_phantom_processes"

    /** What Developer options → "Disable child process restrictions" writes (Android 12L+). */
    const val PHANTOM_OFF = "settings put global settings_enable_monitor_phantom_procs false"

    enum class Phantom { NOT_APPLICABLE, OFF, ON, UNKNOWN }

    /**
     * Android 12 (API 31) added a killer for apps' child processes (32 in total, all apps). It is
     * off when the 12L+ flag is false or the limit was raised; unset means on.
     */
    fun phantomOf(sdk: Int, stdout: String?): Phantom {
        if (sdk < 31) return Phantom.NOT_APPLICABLE
        val lines = stdout?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return Phantom.UNKNOWN
        val flag = lines.getOrNull(0)
        val max = lines.getOrNull(1)?.toIntOrNull()
        return when {
            flag == "false" -> Phantom.OFF
            max != null && max >= 1_000 -> Phantom.OFF
            flag == "true" || flag == "null" -> Phantom.ON
            else -> Phantom.UNKNOWN
        }
    }
}
