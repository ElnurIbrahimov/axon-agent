package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9 (B4 review minor): Axon's own package was written out in three places (the screen guard twice,
 * the accessibility service's click check). It is one constant now, and this keeps it the build's
 * application id: a renamed app id would otherwise let the agent tap Axon's own screens.
 */
class PackagePrefixTest {

    @Test
    fun `the prefix is this build's application id, whatever suffix the build adds`() {
        val id = me.rerere.rikkahub.BuildConfig.APPLICATION_ID
        assertTrue(id, id == AXON_PACKAGE_PREFIX || id.startsWith("$AXON_PACKAGE_PREFIX."))
    }
}
