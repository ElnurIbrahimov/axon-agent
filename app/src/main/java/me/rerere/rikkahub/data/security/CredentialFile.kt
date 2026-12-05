package me.rerere.rikkahub.data.security

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One encrypted sign-in file (Codex, Gemini, Grok accounts).
 *
 * A write goes to a temp file that replaces the real one in a single move, so a crash mid-write
 * never leaves half a file. A file that could not be read (a keystore hiccup, a damaged file) is
 * never overwritten: the first write after a failed read moves it aside as
 * `<name>.unreadable-<time>`, so "could not decrypt" does not silently become "no accounts".
 */
internal class CredentialFile(private val file: File) {
    @Volatile
    private var unreadable = false

    fun <T> read(decode: (ByteArray) -> T, empty: () -> T): T {
        if (!file.exists()) return empty()
        return runCatching { decode(file.readBytes()) }.getOrElse {
            unreadable = true
            empty()
        }
    }

    @Synchronized
    fun write(bytes: ByteArray) {
        if (unreadable && file.exists()) {
            file.renameTo(File(file.parentFile, "${file.name}.unreadable-${System.currentTimeMillis()}"))
        }
        unreadable = false
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(
            temporary.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }
}
