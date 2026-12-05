package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import org.junit.Assert.assertEquals
import org.junit.Test

/** Page titles, the greeting and dialog titles are serif; everything else stays Inter. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
class TypographyTest {

    private val t = Typography

    @Test
    fun `display, headline and titleLarge are set in Source Serif`() {
        mapOf(
            "displayLarge" to t.displayLarge, "displayMedium" to t.displayMedium, "displaySmall" to t.displaySmall,
            "headlineLarge" to t.headlineLarge, "headlineMedium" to t.headlineMedium, "headlineSmall" to t.headlineSmall,
            "titleLarge" to t.titleLarge,
            "displayLargeEmphasized" to t.displayLargeEmphasized, "headlineSmallEmphasized" to t.headlineSmallEmphasized,
            "titleLargeEmphasized" to t.titleLargeEmphasized,
        ).forEach { (name, style) -> assertEquals(name, SourceSerif, style.fontFamily) }
    }

    @Test
    fun `content roles put the thing itself in the serif, larger`() {
        assertEquals(SourceSerifText, t.contentTitle.fontFamily)
        assertEquals(SourceSerifText, t.contentBody.fontFamily)
        assertEquals(SourceSerif, t.greeting.fontFamily)
        assertEquals(Inter, t.contentLine.fontFamily)
        assertEquals(20f, t.contentTitle.fontSize.value, 0.01f)
        assertEquals(17f, t.contentBody.fontSize.value, 0.01f)
        assertEquals(16f, t.contentLine.fontSize.value, 0.01f)
        assertEquals(32f, t.greeting.fontSize.value, 0.01f)
    }

    @Test
    fun `everything else is set in Inter`() {
        mapOf(
            "titleMedium" to t.titleMedium, "titleSmall" to t.titleSmall,
            "bodyLarge" to t.bodyLarge, "bodyMedium" to t.bodyMedium, "bodySmall" to t.bodySmall,
            "labelLarge" to t.labelLarge, "labelMedium" to t.labelMedium, "labelSmall" to t.labelSmall,
            "titleMediumEmphasized" to t.titleMediumEmphasized, "bodyLargeEmphasized" to t.bodyLargeEmphasized,
            "labelLargeEmphasized" to t.labelLargeEmphasized,
        ).forEach { (name, style) -> assertEquals(name, Inter, style.fontFamily) }
    }
}
