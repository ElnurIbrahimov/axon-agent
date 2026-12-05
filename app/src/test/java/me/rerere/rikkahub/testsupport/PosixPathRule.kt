package me.rerere.rikkahub.testsupport

import me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard
import org.junit.rules.ExternalResource
import java.io.File

/**
 * Lets the path-safety suites run on a Windows host.
 *
 * Windows resolves an absolute POSIX path against the current drive ("/system" becomes
 * "D:/system"), so the rules for system prefixes, other apps' sandboxes and shared storage could
 * never match there and these suites used to skip themselves (120 tests that had never run).
 * While a test runs, this rule makes [PathSafetyGuard] resolve absolute POSIX paths the way
 * Android does; every other path keeps the real canonical form. It is a no-op on a POSIX host,
 * where the real resolver already behaves like the phone.
 *
 * The stand-in does not follow symlinks; the symlink cases keep using real temp folders, whose
 * paths are not POSIX-absolute on Windows and so still go through the real resolver.
 */
class PosixPathRule : ExternalResource() {
    private var saved: ((String) -> String)? = null

    override fun before() {
        if (File.separatorChar != '\\') return
        val real = PathSafetyGuard.canonicalize
        saved = real
        PathSafetyGuard.canonicalize = { raw -> if (raw.startsWith("/")) posixNormalize(raw) else real(raw) }
    }

    override fun after() {
        saved?.let { PathSafetyGuard.canonicalize = it }
        saved = null
    }
}

/**
 * Collapses `.`, `..` and repeated `/` in an absolute POSIX path without touching the
 * filesystem. `..` at the root stays at the root, as on Linux.
 */
fun posixNormalize(path: String): String {
    val out = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> out.removeLastOrNull()
            else -> out.addLast(segment)
        }
    }
    return "/" + out.joinToString("/")
}
