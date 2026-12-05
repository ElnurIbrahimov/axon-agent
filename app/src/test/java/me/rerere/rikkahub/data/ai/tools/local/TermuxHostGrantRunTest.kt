package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1 fix round 2: a call a host grant covers runs in an environment the app sets: no chat prelude
 * (no carried exports, no ~/.axon/ctx env, no carried folder), a fixed minimal env, and curl with
 * `-q` first / wget with `--no-config --max-redirect=0`.
 */
class TermuxHostGrantRunTest {

    private fun run(command: String) = buildJsonObject { put("command", JsonPrimitive(command)) }

    @Test
    fun `a covered call runs clean, without the chat prelude`() {
        val (exe, args) = hostGrantInvocation(run("curl -s https://api.example.com/v1 | jq '.items'"), "api.example.com")!!
        assertEquals("/data/data/com.termux/files/usr/bin/env", exe)
        // Wave 3: HOME is an empty folder of its own for each run, so jq, curl and wget read no
        // ~/.jq, ~/.netrc or ~/.wget-hsts of his.
        val home = args[1]
        assertTrue(home, home.startsWith("HOME=/data/data/com.termux/files/usr/tmp/axon-grant-"))
        val (_, again) = hostGrantInvocation(run("curl -s https://api.example.com/v1 | jq '.items'"), "api.example.com")!!
        assertTrue("a fresh folder each run", again[1] != home)
        assertEquals(
            listOf(
                "-i",
                home,
                "PREFIX=/data/data/com.termux/files/usr",
                "PATH=/data/data/com.termux/files/usr/bin",
                "TMPDIR=/data/data/com.termux/files/usr/tmp",
                "LANG=en_US.UTF-8",
                "/data/data/com.termux/files/usr/bin/bash",
                "--noprofile",
                "--norc",
                "-c",
                "curl -q -s https://api.example.com/v1 | jq '.items'",
            ),
            args.toList(),
        )
        assertFalse("no chat prelude", args.any { "__axon" in it || "DEBIAN_FRONTEND" in it })
        val (_, wget) = hostGrantInvocation(run("wget -qO - https://api.example.com/x"), "api.example.com")!!
        assertTrue(wget.last().startsWith("wget --no-config --max-redirect=0 "))
    }

    @Test
    fun `only a call the grant covers for that very host runs clean`() {
        assertNull("no grant", hostGrantInvocation(run("curl -s https://api.example.com/v1"), null))
        assertNull("another host", hostGrantInvocation(run("curl -s https://api.example.com/v1"), "other.example.com"))
        assertNull("outside the grammar", hostGrantInvocation(run("curl -s -d x https://api.example.com/v1"), "api.example.com"))
    }
}
