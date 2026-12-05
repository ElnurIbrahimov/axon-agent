package me.rerere.rikkahub.data.ai.tools

/**
 * One place to record a failed readback.
 *
 * The effect-contract sweep added ~69 `runCatching { ... }.getOrNull()` readbacks. A swallowed failure
 * is exactly the defect the sweep exists to remove, so those sites log before falling back - but doing
 * that inline cost two branches per site, and `android.util.Log` throws "not mocked" on the JVM, so the
 * log call itself had to be guarded. Both concerns belong in ONE helper rather than 69 copies:
 *
 *  - the try/catch lives here, so the 69 call sites add no branches of their own;
 *  - logging can never alter control flow, in tests or on device: a failed log is swallowed, and the
 *    caller still returns its fallback value exactly as before.
 */
internal fun logReadbackFailure(failure: Throwable) {
    runCatching {
        android.util.Log.w("ToolEffect", "readback failed", failure)
    }
}
