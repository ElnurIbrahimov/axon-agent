package me.rerere.rikkahub.utils

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Padding arithmetic gives the plain sums, and reads its operands only when a side is asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PaddingArithmeticTest {

    @get:Rule
    val compose = createComposeRule()

    private val relative = PaddingValues(start = 1.dp, top = 2.dp, end = 3.dp, bottom = 4.dp)
    private val absolute = PaddingValues.Absolute(left = 10.dp, top = 20.dp, right = 30.dp, bottom = 40.dp)

    @Test
    fun `a sum is the side-by-side sum in both directions`() {
        val sum = relative + absolute

        assertSides(sum, LayoutDirection.Ltr, start = 11.dp, top = 22.dp, end = 33.dp, bottom = 44.dp)
        // Right to left, the absolute left side is the end and its right side the start.
        assertSides(sum, LayoutDirection.Rtl, start = 31.dp, top = 22.dp, end = 13.dp, bottom = 44.dp)
    }

    @Test
    fun `a difference takes each side away and stops at zero`() {
        val sum = relative + absolute
        LayoutDirection.entries.forEach { direction ->
            assertSides(
                sum - absolute,
                direction,
                start = relative.calculateStartPadding(direction),
                top = 2.dp,
                end = relative.calculateEndPadding(direction),
                bottom = 4.dp,
            )
        }
        assertSides(relative - absolute, LayoutDirection.Ltr, start = 0.dp, top = 0.dp, end = 0.dp, bottom = 0.dp)
    }

    @Test
    fun `only keeps the chosen sides in both directions`() {
        assertSides(relative.only(top = true), LayoutDirection.Ltr, start = 0.dp, top = 2.dp, end = 0.dp, bottom = 0.dp)
        assertSides(relative.only(bottom = true), LayoutDirection.Rtl, start = 0.dp, top = 0.dp, end = 0.dp, bottom = 4.dp)
        assertSides(relative.only(start = true), LayoutDirection.Ltr, start = 1.dp, top = 0.dp, end = 0.dp, bottom = 0.dp)
        assertSides(relative.only(start = true), LayoutDirection.Rtl, start = 1.dp, top = 0.dp, end = 0.dp, bottom = 0.dp)
        assertEquals(0.dp, relative.only(start = true).calculateRightPadding(LayoutDirection.Ltr))
        assertEquals(1.dp, relative.only(start = true).calculateRightPadding(LayoutDirection.Rtl))
    }

    @Test
    fun `a sum handed to the layout does not recompose its caller`() {
        val top = mutableStateOf(10.dp)
        val moving = object : PaddingValues {
            override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateTopPadding() = top.value
            override fun calculateRightPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateBottomPadding() = 0.dp
        }
        lateinit var density: Density
        var compositions = 0
        var measuredTopPx = -1
        compose.setContent {
            density = LocalDensity.current
            SideEffect { compositions++ }
            val padding = moving + PaddingValues(top = 8.dp)
            Box(
                Modifier.layout { measurable, constraints ->
                    measuredTopPx = padding.calculateTopPadding().roundToPx()
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                },
            )
        }
        compose.waitForIdle()
        assertEquals(with(density) { 18.dp.roundToPx() }, measuredTopPx)

        compose.runOnIdle { top.value = 40.dp }
        compose.waitForIdle()

        assertEquals("the new padding never reached the layout", with(density) { 48.dp.roundToPx() }, measuredTopPx)
        assertEquals("the padding change recomposed the caller", 1, compositions)
    }

    private fun assertSides(padding: PaddingValues, direction: LayoutDirection, start: Dp, top: Dp, end: Dp, bottom: Dp) {
        assertEquals("start ($direction)", start, padding.calculateStartPadding(direction))
        assertEquals("top ($direction)", top, padding.calculateTopPadding())
        assertEquals("end ($direction)", end, padding.calculateEndPadding(direction))
        assertEquals("bottom ($direction)", bottom, padding.calculateBottomPadding())
    }
}
