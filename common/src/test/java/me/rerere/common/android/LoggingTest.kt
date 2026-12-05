package me.rerere.common.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.6 - logging flags come from an explicit installed [LoggingConfig],
 * not from mutable BuildConfig-derived setters. [Logging] is a singleton, so the tests set
 * the state explicitly instead of relying on a default.
 */
class LoggingTest {

    @Test
    fun `installing a config flips the debug gate exactly once`() {
        Logging.install(LoggingConfig.RELEASE)
        assertFalse(Logging.isDebugLoggingEnabled())

        Logging.install(LoggingConfig(debugLoggingEnabled = true))
        assertTrue(Logging.isDebugLoggingEnabled())

        Logging.install(LoggingConfig.RELEASE)
        assertFalse(Logging.isDebugLoggingEnabled())
        assertTrue(Logging.configuration() == LoggingConfig.RELEASE)
    }

    @Test
    fun `the config seeds request logging and the runtime toggle still works`() {
        Logging.install(LoggingConfig(requestLoggingEnabled = true))
        assertTrue(Logging.isRequestLoggingEnabled())

        Logging.setRequestLoggingEnabled(false)
        assertFalse(Logging.isRequestLoggingEnabled())
        // Re-installing the composition-root config re-seeds it.
        Logging.install(LoggingConfig(requestLoggingEnabled = true))
        assertTrue(Logging.isRequestLoggingEnabled())
        Logging.install(LoggingConfig.RELEASE)
    }
}
