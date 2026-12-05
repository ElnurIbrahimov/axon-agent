package me.rerere.common.android

/**
 * Explicit logging configuration.
 *
 * The debug-logging gate used to be a mutable global (`Logging.setDebugLoggingEnabled(
 * BuildConfig.DEBUG)`) set from Application code, so any component could flip it and the
 * build type leaked into modules that do not own a BuildConfig. The composition root now
 * constructs one immutable [LoggingConfig] and installs it explicitly; readers (including
 * modules below :app) only ever see the installed snapshot. An injected Koin binding also
 * makes the value available to components that want it directly instead of the global read.
 */
data class LoggingConfig(
    /** Verbose request/response body logging - debug builds only (prompts/tool results). */
    val debugLoggingEnabled: Boolean = false,
    /** Initial state of the user-facing request-log ring; the Settings toggle can change it. */
    val requestLoggingEnabled: Boolean = false,
) {
    companion object {
        /** Release-safe defaults: no verbose bodies, no request capture. */
        val RELEASE = LoggingConfig()
    }
}
