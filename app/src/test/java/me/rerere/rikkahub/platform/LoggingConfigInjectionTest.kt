package me.rerere.rikkahub.platform

import java.io.File
import me.rerere.common.android.Logging
import me.rerere.common.android.LoggingConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.6 - the build type reaches sub-:app modules through one injected
 * LoggingConfig at the composition root, not through a mutable BuildConfig global.
 */
class LoggingConfigInjectionTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the config is immutable and release defaults are closed`() {
        assertFalse(LoggingConfig.RELEASE.debugLoggingEnabled)
        assertFalse(LoggingConfig.RELEASE.requestLoggingEnabled)
        Logging.install(LoggingConfig(debugLoggingEnabled = true))
        assertTrue(Logging.isDebugLoggingEnabled())
        Logging.install(LoggingConfig.RELEASE)
        assertFalse(Logging.isDebugLoggingEnabled())
    }

    @Test
    fun `the composition root installs the injected config`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "the mutable BuildConfig-derived setter is gone from main code",
            app.contains("Logging.setDebugLoggingEnabled("),
        )
        assertTrue("the app installs the config", app.contains("Logging.install(get<me.rerere.common.android.LoggingConfig>())"))

        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/AppModule.kt").readText().replace("\r\n", "\n")
        assertTrue("the config is provided once by DI", module.contains("me.rerere.common.android.LoggingConfig("))
        assertTrue("the build type is the explicit source", module.contains("me.rerere.rikkahub.BuildConfig.DEBUG"))

        val common = repoFile("common/src/main/java/me/rerere/common/android/LoggingConfig.kt").readText().replace("\r\n", "\n")
        assertTrue("config is an explicit immutable data class", common.contains("data class LoggingConfig("))
        assertTrue("release defaults documented", common.contains("RELEASE"))
    }
}
