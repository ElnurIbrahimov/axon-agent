package me.rerere.rikkahub.testsupport

import androidx.compose.ui.platform.AndroidUiDispatcher
import kotlin.coroutines.ContinuationInterceptor

/**
 * Compose's [AndroidUiDispatcher.Main] is one instance per test JVM, and Paging's
 * `collectAsLazyPagingItems` presents its rows on it. When an earlier test ends with work
 * scheduled there, Robolectric's per-test looper reset drops the posted callback, but the
 * dispatcher keeps its "already scheduled" flag and never posts again: every later paged list
 * stays on its empty state (seen 2026-11-07 as SidebarTest failing only in full runs, with the
 * flag set and two tasks queued). Runs whatever is queued and clears both flags.
 *
 * Call on the test (main) thread before composing a paged list.
 */
internal fun drainAndroidUiDispatcher() {
    val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
    val type = dispatcher.javaClass
    type.getDeclaredMethod("performTrampolineDispatch").apply { isAccessible = true }.invoke(dispatcher)
    type.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }.setBoolean(dispatcher, false)
}
