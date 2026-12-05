package me.rerere.workspace

import org.junit.Assume
import java.io.File

/**
 * A POSIX shell on the machine running the tests: the system one on Linux and macOS, Git Bash on
 * Windows. These suites used to skip themselves on Windows, so the workspace command path never
 * ran on the machine the gate runs on.
 */
private val testShell: String? by lazy {
    listOf(
        "/bin/sh",
        "C:/Program Files/Git/bin/bash.exe",
        "C:/Program Files/Git/usr/bin/bash.exe",
    ).firstOrNull { File(it).canExecute() }
}

/** A [HostShellRunner] on [testShell]; skips the test when the host has no POSIX shell at all. */
internal fun hostShellRunner(): HostShellRunner {
    Assume.assumeTrue("needs a POSIX shell (Git Bash on Windows)", testShell != null)
    return HostShellRunner(testShell!!)
}
