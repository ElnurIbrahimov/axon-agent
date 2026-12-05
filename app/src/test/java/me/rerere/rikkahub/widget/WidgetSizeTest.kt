package me.rerere.rikkahub.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Premium batch 2 - "Today at a glance" drops rows instead of clipping its pills: a one-row
 * widget is just Ask and Today, the default 3x2 adds the greeting and the next due item, and a
 * tall one adds the most recent chat.
 */
class WidgetSizeTest {

    @Test
    fun `each height gets the rows that fit`() {
        assertEquals(WidgetSize.MINI, widgetSizeFor(40))
        assertEquals(WidgetSize.MINI, widgetSizeFor(91))
        assertEquals(WidgetSize.REGULAR, widgetSizeFor(92))
        assertEquals("the default 2-row widget", WidgetSize.REGULAR, widgetSizeFor(110))
        assertEquals(WidgetSize.TALL, widgetSizeFor(170))
        assertEquals(WidgetSize.TALL, widgetSizeFor(400))
        assertEquals("a launcher that reports no size gets the regular rows", WidgetSize.REGULAR, widgetSizeFor(0))
    }

    @Test
    fun `the size steps grow with height, from zero`() {
        val steps = WidgetSize.entries.map { it.fromHeightDp }
        assertEquals(0, steps.first())
        assertTrue(steps.zipWithNext().all { (a, b) -> a < b })
    }
}
