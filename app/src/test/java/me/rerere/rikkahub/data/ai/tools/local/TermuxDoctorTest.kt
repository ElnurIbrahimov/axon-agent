package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** What the Doctor reads from Termux and from Android's child-process limit. */
class TermuxDoctorTest {

    @Test
    fun `the smoke script reports the Termux build and what is missing`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val r = HostBash.run("export TERMUX_APK_RELEASE=F_DROID TERMUX_VERSION=0.118.3; " + TermuxDoctor.SMOKE_SCRIPT)

        val smoke = TermuxDoctor.parseSmoke(r.output)!!
        assertEquals("0.118.3 (F-Droid)", smoke.label)
        // Not a Termux host: termux-wake-lock and am are surely absent, and named.
        assertTrue(smoke.missing.toString(), "termux-wake-lock" in smoke.missing)
        assertTrue(smoke.missing.all { it in TermuxDoctor.NEEDED })
    }

    @Test
    fun `missing commands become one install line`() {
        val smoke = TermuxDoctor.parseSmoke("RKSMOKE||\nmissing=tmux\nmissing=base64\nmissing=sha256sum\nRKSMOKE_DONE\n")!!
        assertEquals("pkg install -y tmux coreutils", smoke.installCommand)
        assertNull(smoke.label)
        assertNull(TermuxDoctor.parseSmoke("RKSMOKE|F_DROID|0.118.3\n")) // cut short
        assertNull(TermuxDoctor.Smoke("GITHUB", null, emptyList()).installCommand)
        assertEquals("GitHub", TermuxDoctor.Smoke("GITHUB", null, emptyList()).label)
    }

    @Test
    fun `the Play build is recognised by its version name`() {
        assertTrue(TermuxDoctor.isPlayBuild("googleplay.2024.01.12"))
        assertFalse(TermuxDoctor.isPlayBuild("0.118.3"))
        assertFalse(TermuxDoctor.isPlayBuild(null))
    }

    @Test
    fun `the child-process limit reads as on, off or unknown`() {
        assertEquals(TermuxDoctor.Phantom.NOT_APPLICABLE, TermuxDoctor.phantomOf(30, "null\n32\n"))
        assertEquals(TermuxDoctor.Phantom.ON, TermuxDoctor.phantomOf(34, "null\n32\n"))
        assertEquals(TermuxDoctor.Phantom.ON, TermuxDoctor.phantomOf(34, "true\nnull\n"))
        assertEquals(TermuxDoctor.Phantom.OFF, TermuxDoctor.phantomOf(34, "false\n32\n"))
        assertEquals(TermuxDoctor.Phantom.OFF, TermuxDoctor.phantomOf(31, "null\n2147483647\n"))
        assertEquals(TermuxDoctor.Phantom.UNKNOWN, TermuxDoctor.phantomOf(34, null))
    }
}
