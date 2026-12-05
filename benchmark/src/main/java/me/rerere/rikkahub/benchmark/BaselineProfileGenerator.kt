package me.rerere.rikkahub.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * I7.2 - generates the baseline profile from the real entry path (AxonApp, then RouteActivity).
 * The generated baseline-prof.txt is written under this module's build outputs; copy it to
 * app/src/main/baselineProfiles/baseline-prof.txt (ritual in
 * docs/references/startup-baseline.md).
 *
 * Journeys: cold start into the chat the app reopens, its messages scrolled both ways (markdown,
 * code blocks), then the drawer, Today from its first row, and the drawer's chat list.
 *
 * Seed the AVD first: restore a backup that holds a long chat (or send a few dozen messages) and
 * leave that chat open, so the app reopens it on launch. On an empty install the chat journey
 * profiles an empty list, which is what the old generator did.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(
        packageName = TARGET_PACKAGE,
        maxIterations = 8,
    ) {
        pressHome()
        startActivityAndWait()
        device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).depth(0)), 10_000)
        device.waitForIdle()

        // The chat the app reopens: back through its history, then forward again.
        swipeVertically(times = 3, towardsTop = true)
        swipeVertically(times = 3, towardsTop = false)

        // Today, from the drawer's first row.
        if (openDrawer()) {
            device.wait(Until.findObject(By.text("Today")), 3_000)?.let { today ->
                today.click()
                device.waitForIdle()
                swipeVertically(times = 2, towardsTop = false)
                device.pressBack()
                device.waitForIdle()
            }
        }

        // The drawer's chat list, scrolled, then closed.
        if (openDrawer()) {
            swipeVertically(times = 2, towardsTop = false)
            device.pressBack()
            device.waitForIdle()
        }
    }

    /** Opens the chat drawer from its Menu button; false when the button is not on screen. */
    private fun MacrobenchmarkScope.openDrawer(): Boolean {
        val menu = device.wait(Until.findObject(By.desc("Menu")), 5_000) ?: return false
        menu.click()
        device.waitForIdle()
        return true
    }

    /** Drags the middle of the screen; [towardsTop] reveals what is above (older messages). */
    private fun MacrobenchmarkScope.swipeVertically(times: Int, towardsTop: Boolean) {
        val x = device.displayWidth / 2
        val upper = device.displayHeight / 4
        val lower = (device.displayHeight * 3) / 4
        repeat(times) {
            if (towardsTop) {
                device.swipe(x, upper, x, lower, 10)
            } else {
                device.swipe(x, lower, x, upper, 10)
            }
            device.waitForIdle()
        }
    }
}
