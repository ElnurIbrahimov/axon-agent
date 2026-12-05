package me.rerere.rikkahub.data.preferences

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** L11-03: the Termux preferences seed must never block the main thread at app start. */
class TermuxPreferencesSeedTest {

    @Test fun `the boot seed never blocks the main thread`() {
        val src = File(
            "src/main/java/me/rerere/rikkahub/data/preferences/TermuxPreferences.kt"
        ).readText().replace("\r\n", "\n")
        assertFalse(
            "the main-thread blocking seed must stay gone",
            Regex("runBlocking\\s*\\{").containsMatchIn(src),
        )
        assertTrue("the seed must run off-main", src.contains("scope.launch(Dispatchers.IO)"))
        assertTrue("the seed still restores the verified stamp", src.contains("restoreVerifiedAt"))
        assertTrue("the seed still snapshots the store", src.contains("val initial = snapshot()"))
    }
}
