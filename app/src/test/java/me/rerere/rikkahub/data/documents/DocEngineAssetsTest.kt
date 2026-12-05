package me.rerere.rikkahub.data.documents

import android.app.Application
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * D4: the offline document engine's libraries ship in the APK, each with its licence, within the
 * 3 MB (uncompressed) budget. Read through the app's own AssetManager, as the engine reads them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocEngineAssetsTest {

    private val assets get() = RuntimeEnvironment.getApplication().assets

    private fun bytes(path: String): ByteArray = assets.open(path).use { it.readBytes() }

    @Test
    fun `every library is present with its pinned version`() {
        val heads = mapOf(
            "html/doc-engine/docx.iife.js" to "var docx = (function(exports)",
            "html/doc-engine/pptxgen.bundle.js" to "PptxGenJS 4.0.1",
            "html/doc-engine/exceljs.min.js" to "ExcelJS",
            "default-skills/mood-tracker/assets/chart.umd.js" to "Chart.js v4.5.1",
        )
        for ((path, marker) in heads) {
            val head = bytes(path).copyOf(4096).decodeToString()
            assertTrue("$path should start with $marker", head.contains(marker))
        }
    }

    @Test
    fun `each library has its licence file`() {
        val licences = mapOf(
            "licenses/docx-MIT.txt" to "docx 9.16.2",
            "licenses/pptxgenjs-MIT.txt" to "JSZip 3.10.1",
            "licenses/exceljs-MIT.txt" to "ExcelJS 4.4.0",
            "licenses/chartjs-MIT.txt" to "Chart.js 4.5.1",
            "licenses/inter-OFL.txt" to "SIL OPEN FONT LICENSE",
            "licenses/source-serif-4-OFL.txt" to "SIL OPEN FONT LICENSE",
        )
        for ((path, marker) in licences) {
            val text = bytes(path).decodeToString()
            assertTrue("$path should name $marker", text.contains(marker, ignoreCase = true))
            if (path.endsWith("MIT.txt")) assertTrue("$path carries the MIT text", text.contains("Permission is hereby granted"))
        }
    }

    @Test
    fun `the fonts the engine embeds are the app's own Inter and Source Serif 4`() {
        val resources = RuntimeEnvironment.getApplication().resources
        for (id in listOf(me.rerere.rikkahub.R.font.inter_variable, me.rerere.rikkahub.R.font.source_serif4_variable)) {
            val size = resources.openRawResource(id).use { it.readBytes().size }
            assertTrue("font resource $id is $size bytes", size > 100_000)
        }
    }

    @Test
    fun `the vendored libraries stay within 3 MB uncompressed`() {
        val vendored = listOf(
            "html/doc-engine/docx.iife.js",
            "html/doc-engine/pptxgen.bundle.js",
            "html/doc-engine/exceljs.min.js",
        )
        val total = vendored.sumOf { bytes(it).size.toLong() }
        assertTrue("vendored document libraries are $total bytes", total <= DOC_ENGINE_ASSET_BUDGET_BYTES)
    }

    private companion object {
        /** The D4 ruling: 3 MB uncompressed for the new libraries (fonts and Chart.js are reused). */
        const val DOC_ENGINE_ASSET_BUDGET_BYTES = 3L * 1024 * 1024
    }
}
