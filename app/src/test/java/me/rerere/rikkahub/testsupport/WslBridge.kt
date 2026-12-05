package me.rerere.rikkahub.testsupport

import me.rerere.rikkahub.data.ai.tools.local.TermuxBridgeClient
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * The real axon-bridge (the x86_64 build in workspace jniLibs, a static binary) run in WSL, for
 * tests on a Windows machine that has it. [start] returns null anywhere else; callers skip then.
 */
internal object WslBridge {
    internal class Running(private val process: Process, val port: Int, val token: ByteArray) : Closeable {
        /** Connect, retrying while the helper comes up; null if it never did. */
        fun connect(): TermuxBridgeClient? {
            repeat(200) {
                try {
                    return TermuxBridgeClient.connect(port, token)
                } catch (e: IOException) {
                    Thread.sleep(100)
                }
            }
            return null
        }

        override fun close() {
            process.destroy()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    /**
     * Start a helper. [home] defaults to a fresh folder per helper; two helpers given the same one
     * share `~/.axon` (the second replaces the first, as after an Axon restart).
     */
    fun start(home: String? = null): Running? {
        if (!System.getProperty("os.name").orEmpty().startsWith("Windows")) return null
        val bin = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "workspace/src/main/jniLibs/x86_64/libaxonbridge.so") }
            .firstOrNull { it.exists() } ?: return null
        val path = bin.absolutePath
        val wslPath = "/mnt/" + path[0].lowercaseChar() + path.substring(2).replace('\\', '/')
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val port = 30_000 + SecureRandom().nextInt(20_000)
        return try {
            // Run a private copy named by its content: a binary rebuilt in place under a helper
            // still running from the Windows drive can be mapped half old, half new.
            val run = "b=/tmp/axb-\$(sha256sum '$wslPath' | cut -c1-16); " +
                "[ -x \"\$b\" ] || { cp '$wslPath' \"\$b.\$\$\" && chmod +x \"\$b.\$\$\" && mv \"\$b.\$\$\" \"\$b\"; }; " +
                "HOME=${home ?: "/tmp/axbt-$port"}; export HOME; mkdir -p \"\$HOME\"; exec \"\$b\""
            val p = ProcessBuilder("wsl", "-e", "sh", "-c", run)
                .redirectErrorStream(true)
                .start()
            p.outputStream.write("$port ${token.joinToString("") { "%02x".format(it) }}\n".toByteArray())
            p.outputStream.flush()
            Running(p, port, token)
        } catch (e: IOException) {
            null
        }
    }
}
