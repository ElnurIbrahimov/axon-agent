package me.rerere.rikkahub.testsupport

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A real bash on the machine running the tests, so the scripts Axon hands to Termux are run, not
 * only read. Linux/macOS have one at /bin/bash; on Windows, Git for Windows ships one. Paths
 * handed to it use forward slashes, which Git Bash accepts.
 */
object HostBash {
    val path: String? by lazy {
        listOf(
            "/bin/bash",
            "/usr/bin/bash",
            "C:/Program Files/Git/bin/bash.exe",
            "C:/Program Files/Git/usr/bin/bash.exe",
        ).firstOrNull { File(it).canExecute() }
    }

    data class Result(val exitCode: Int, val output: String, val finished: Boolean)

    /**
     * `bash -c script $0 args...` as a command line. The script goes through a file: on Windows the
     * JVM does not escape double quotes inside an argument, so a script with `"` arrived mangled.
     * Sourcing keeps `$0` and `$@` exactly as `bash -c` sets them.
     */
    fun command(script: String, vararg args: String): List<String> {
        val file = java.io.File.createTempFile("axon-script", ".sh").apply { deleteOnExit(); writeText(script) }
        if (args.isEmpty()) return listOf(path!!, "-c", ". '${slash(file)}'")
        // The rest of the arguments also go through a file (NUL-separated): Windows caps a whole
        // command line at 32K characters, and the file tools pass 96K-character pieces.
        val rest = java.io.File.createTempFile("axon-args", ".bin").apply {
            deleteOnExit()
            writeBytes(args.drop(1).joinToString("") { it + "\u0000" }.toByteArray(Charsets.UTF_8))
        }
        // The loader holds double quotes, so it goes through a file as well.
        val loader = java.io.File.createTempFile("axon-loader", ".sh").apply {
            deleteOnExit()
            writeText(
                "mapfile -d '' -t __axon_args < '${slash(rest)}'; set -- \"\${__axon_args[@]}\"; " +
                    "unset __axon_args; . '${slash(file)}'\n",
            )
        }
        return listOf(path!!, "-c", ". '${slash(loader)}'", args[0])
    }

    private fun slash(f: java.io.File) = f.absolutePath.replace('\\', '/')

    /** Run `bash -c script $0 args...`, output and error merged. */
    fun run(script: String, vararg args: String, timeoutSeconds: Long = 20): Result {
        val process = builder(command(script, *args)).start()
        process.outputStream.close()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        val out = process.inputStream.readBytes().toString(Charsets.UTF_8)
        return Result(if (finished) process.exitValue() else -1, out, finished)
    }

    /**
     * A process with this bash's own tools first on PATH. Started from the JVM on Windows, a bare
     * `bash -c` sees the Windows PATH, where `bash` is the WSL launcher and `cat` does not exist.
     */
    fun builder(command: List<String>): ProcessBuilder {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        val p = path!!
        if (p.startsWith("C:/Program Files/Git/")) {
            val env = pb.environment()
            val key = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
            env[key] = "C:\\Program Files\\Git\\usr\\bin;C:\\Program Files\\Git\\bin;" + env[key].orEmpty()
        }
        return pb
    }

    /** A fresh temp folder, as a forward-slash path bash can use. */
    fun tempDir(): String = kotlin.io.path.createTempDirectory("axon-bash").toFile().absolutePath.replace('\\', '/')
}
