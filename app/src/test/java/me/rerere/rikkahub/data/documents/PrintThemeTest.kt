package me.rerere.rikkahub.data.documents

import android.app.Application
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * D6: what Axon prints is a document, not a screenshot of the dark chat theme: A4 pages, light
 * colours, page-break rules and bordered tables, in the reply preview (mark.html) and in the
 * engine's own PDFs (doc.css, which also embeds the bundled fonts).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrintThemeTest {

    private fun asset(path: String) = RuntimeEnvironment.getApplication().assets.open(path).use { it.readBytes().decodeToString() }

    @Test
    fun printThemeHasPageRules() {
        val mark = asset("html/mark.html")
        val print = mark.substringAfter("@media print", missingDelimiterValue = "")
        assertTrue("mark.html has a print block", print.isNotEmpty())
        for (rule in listOf("@page { size: A4", "background: #ffffff", "page-break-inside: avoid", "break-after: avoid", "border: 1px solid #8c959f", "display: table-header-group")) {
            assertTrue("mark.html print theme has <$rule>", print.contains(rule))
        }

        val doc = asset("html/doc-engine/doc.css")
        for (rule in listOf("@page { size: A4", "page-break-inside: avoid", "border: 1px solid #8c959f", "display: table-header-group", "url('/fonts/inter.ttf')", "url('/fonts/serif.ttf')")) {
            assertTrue("doc.css has <$rule>", doc.contains(rule))
        }
    }
}
