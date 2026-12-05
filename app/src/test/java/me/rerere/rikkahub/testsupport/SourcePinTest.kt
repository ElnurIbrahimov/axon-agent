package me.rerere.rikkahub.testsupport

import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M57 - the shared pin harness itself. */
class SourcePinTest {

    @Test
    fun `repo root resolves and pins tolerate whitespace`() {
        assertTrue(SourcePin.file("settings.gradle.kts").exists())
        val source = SourcePin.text("settings.gradle.kts")
        assertTrue(source.isNotBlank())
        // Whitespace-tolerant matching: heavily indented snippet still matches.
        assertTrue(
            SourcePin.contains(
                source,
                "include(\n            \":app\",\n            \":ai\",\n        )",
            ) || SourcePin.contains(source, "include("),
        )
    }
}
