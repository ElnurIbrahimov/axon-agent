package me.rerere.rikkahub.benchmark

import android.content.Intent
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.Metric
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Frame timing while a reply streams, on the same reply every run.
 *
 * The :app benchmark build carries a replay endpoint (app/src/benchmark: ReplayServer and
 * ReplayControlProvider) that streams a recorded SSE transcript from its assets with the
 * original inter-event timing. Each iteration seeds the scenario, opens a new chat, sends one
 * message and measures until the reply's last line ("End of replay.") is on screen.
 *
 * Run on an emulator or a test device: seeding adds a "Replay" provider and selects its model,
 * and every iteration leaves a chat behind. [resetReplay] restores the model afterwards.
 *
 *   ./gradlew :benchmark:connectedBenchmarkAndroidTest \
 *       -Pandroid.testInstrumentationRunnerArguments.class=me.rerere.rikkahub.benchmark.StreamingFrameBenchmark
 *
 * Report P50/P90/P99 frameDurationCpuMs and frameOverrunMs, at 60 Hz and (on a phone) 120 Hz.
 * The trace sections are summed per iteration; they read 0 until the app wraps that work in
 * `trace("Axon.…")` calls.
 */
@RunWith(AndroidJUnit4::class)
class StreamingFrameBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    /** About 16 s of reasoning, then a numbered list with bold lead-ins. */
    @Test
    fun reasoningThenList() = streamReply("reasoning-list")

    /** A 60-line Kotlin fence streamed in pieces that ignore line breaks. */
    @Test
    fun codeFence60Lines() = streamReply("code-fence")

    /** A 10x5 table streamed cell by cell. */
    @Test
    fun table10x5() = streamReply("table")

    @After
    fun resetReplay() {
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            .executeShellCommand("content call --uri $CONTROL_URI --method reset")
    }

    @OptIn(ExperimentalMetricApi::class)
    private fun metrics(): List<Metric> =
        listOf<Metric>(FrameTimingMetric()) +
            TRACE_SECTIONS.map { TraceSectionMetric(it, TraceSectionMetric.Mode.Sum) }

    private fun streamReply(scenario: String) = benchmarkRule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = metrics(),
        compilationMode = CompilationMode.DEFAULT,
        iterations = 5,
        setupBlock = {
            // Starts the app process if needed; the provider waits for the app to finish starting.
            device.executeShellCommand("content call --uri $CONTROL_URI --method seed --arg $scenario")
            // From Home, so the launch draws new frames even when the chat screen was on top.
            pressHome()
            startActivityAndWait(Intent(ACTION_NEW_CHAT).setClassName(TARGET_PACKAGE, ROUTE_ACTIVITY))
            val input = device.wait(Until.findObject(By.res(INPUT_TAG)), UI_TIMEOUT_MS)
                ?: error("chat input not found")
            input.setText("Replay $scenario")
            device.waitForIdle()
        },
    ) {
        val send = device.findObject(By.res(SEND_TAG)) ?: error("send button not found")
        send.click()
        device.wait(Until.hasObject(By.textContains(END_OF_REPLY)), REPLY_TIMEOUT_MS)
    }

    private companion object {
        const val CONTROL_URI = "content://$TARGET_PACKAGE.replay"
        const val ACTION_NEW_CHAT = "me.rerere.rikkahub.action.NEW_CHAT"
        const val ROUTE_ACTIVITY = "me.rerere.rikkahub.RouteActivity"

        /** Compose test tags, exposed as resource ids (RouteActivity sets testTagsAsResourceId). */
        const val INPUT_TAG = "chat_input"
        const val SEND_TAG = "chat_send_button"

        /** The last line of every transcript in app/src/benchmark/assets/replay. */
        const val END_OF_REPLY = "End of replay"
        const val UI_TIMEOUT_MS = 10_000L
        const val REPLY_TIMEOUT_MS = 60_000L

        /** Sections the streaming path should emit (see the streaming assessment, section 3). */
        val TRACE_SECTIONS = listOf("Axon.reveal")
    }
}
