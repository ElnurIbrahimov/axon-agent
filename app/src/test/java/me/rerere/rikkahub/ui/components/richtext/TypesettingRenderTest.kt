package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A finished reply keeps its reading rhythm (each block is drawn from its own parse, and still gets
 * its gap), list numbers read in full ink with tabular figures, and bare links are not italic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TypesettingRenderTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(markdown: String) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme(colorScheme = lightColorScheme(onSurfaceVariant = MUTED)) {
                    CompositionLocalProvider(LocalContentColor provides INK) {
                        MarkdownBlock(content = markdown)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun SemanticsNode.box(): Rect =
        Rect(positionInRoot.x, positionInRoot.y, positionInRoot.x + size.width, positionInRoot.y + size.height)

    private fun node(text: String) = compose.onNodeWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNode()

    private fun layoutOf(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node(text).config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.first()
    }

    @Test
    fun `two finished paragraphs keep the block gap between them`() {
        show("The first paragraph ends here.\n\nThe second paragraph starts here.")
        val first = node("The first paragraph").box()
        val second = node("The second paragraph").box()
        val gap = second.top - first.bottom
        val block = with(compose.density) { 14.dp.toPx() }
        assertTrue("gap $gap px, block $block px", gap >= block - 1f)
    }

    @Test
    fun `list numbers are drawn in the text's ink with tabular figures, bullets step back`() {
        show("1. First step\n2. Second step\n\n- A loose point")
        val number = layoutOf("1.").layoutInput.style
        assertEquals(INK, number.color)
        assertTrue(number.fontFeatureSettings.orEmpty().contains("tnum"))
        assertEquals(MUTED.copy(alpha = 0.55f), layoutOf("•").layoutInput.style.color)
    }

    @Test
    fun `a bare link is not italic`() {
        show("See https://example.com/docs today.")
        val text = node("https://example.com/docs").config[SemanticsProperties.Text].single()
        val at = text.text.indexOf("https://example.com/docs")
        val italic = text.spanStyles.any { it.start <= at && at < it.end && it.item.fontStyle == FontStyle.Italic }
        assertTrue("the link is drawn upright", !italic)
    }

    private companion object {
        val INK = Color(0xFF2B2A27)
        val MUTED = Color(0xFF68645B)
    }
}
