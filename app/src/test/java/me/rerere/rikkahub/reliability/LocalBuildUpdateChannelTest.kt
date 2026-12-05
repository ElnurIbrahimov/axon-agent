package me.rerere.rikkahub.reliability

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 6.6 - `check_app_updates` compared this local build's version against
 * `ExTV/rikkahub-agent` releases. This branch is never pushed, so those tags belong to the
 * upstream project: the tool reported "you are 90 versions behind", a comparison between two
 * unrelated version lines. A local build now reports `local_build` instead.
 *
 * The detection itself is the testable part; the payload is assembled around it.
 */
class LocalBuildUpdateChannelTest {

    @Test
    fun `a myagent build is local`() {
        assertTrue(isLocalForkBuild("2.8.90-myagent"))
    }

    @Test
    fun `the suffix is matched case-insensitively`() {
        assertTrue(isLocalForkBuild("2.8.90-MyAgent"))
    }

    @Test
    fun `an upstream-shaped version is not local`() {
        assertFalse(isLocalForkBuild("2.8.90"))
    }

    @Test
    fun `an upstream prerelease tag is not local`() {
        assertFalse(isLocalForkBuild("2.9.0-beta.1"))
    }

    @Test
    fun `an empty version is not treated as local`() {
        assertFalse(isLocalForkBuild(""))
    }
}
