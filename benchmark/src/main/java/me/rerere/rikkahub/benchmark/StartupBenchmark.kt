package me.rerere.rikkahub.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The :app benchmark build type's own package (applicationIdSuffix ".benchmark", full flavor). */
internal const val TARGET_PACKAGE = "excp.rikkahub.benchmark"

/**
 * I7.2 - startup benchmark mirroring the app's real entry (RouteActivity, singleTask).
 * Complements tools/startup_bench.sh (logcat am_activity_launch_time on a debug build)
 * with a release-like, profiled measurement: cold and warm startup, first-frame based.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupCold() = benchmarkRule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = CompilationMode.DEFAULT,
        iterations = 5,
        startupMode = StartupMode.COLD,
        setupBlock = {
            pressHome()
        },
    ) {
        startActivityAndWait()
        // The route shell must have drawn a window before measurement stops; waiting on
        // the package keeps slow emulator boots honest instead of under-reporting.
        device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).depth(0)), 10_000)
    }

    @Test
    fun startupWarm() = benchmarkRule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = CompilationMode.DEFAULT,
        iterations = 5,
        startupMode = StartupMode.WARM,
        setupBlock = {
            pressHome()
        },
    ) {
        startActivityAndWait()
    }
}
