package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.SystemPromptBuilder
import me.rerere.rikkahub.data.ai.tools.local.DocMakerQuota
import me.rerere.rikkahub.data.ai.tools.local.DocumentMakers
import me.rerere.rikkahub.data.ai.tools.local.readFileTool
import me.rerere.rikkahub.data.ai.tools.local.renderChartTool
import me.rerere.rikkahub.data.ai.tools.local.writeTextFileTool
import me.rerere.rikkahub.data.documents.DocFormat
import me.rerere.rikkahub.data.documents.DocumentRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * D9: the model finds the document makers when he says "presentation", "Word", "Excel" or "PDF"
 * (in English, Azerbaijani or Russian), the prompt says which tool makes which file, and
 * write_text_file no longer writes Markdown into a .docx and calls it done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocumentDiscoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()

    private fun catalogue() = DocumentMakers(
        context = app,
        renderer = object : DocumentRenderer {
            override suspend fun render(format: DocFormat, specJson: String, title: String) = ByteArray(0)
        },
        chatFileUrls = { emptyList() },
        quota = object : DocMakerQuota {
            override fun usedToday(nowMs: Long) = 0
            override fun tryReserve(nowMs: Long) = true
            override fun release(nowMs: Long) = Unit
        },
    ).tools(ToolInvocationContext.EMPTY) + listOf(writeTextFileTool(app), readFileTool(), renderChartTool())

    @Test
    fun toolSearchFindsMakeSlidesForPresentation() {
        val full = catalogue()
        val first = { query: String -> rankToolMatches(query, full).first().name }

        assertEquals("make_slides", first("make a presentation"))
        assertEquals("make_slides", first("powerpoint deck"))
        assertEquals("make_slides", first("təqdimat hazırla"))
        assertEquals("make_slides", first("сделай презентацию"))
        assertEquals("make_document", first("word document"))
        assertEquals("make_document", first("pdf"))
        assertEquals("make_document", first("docx"))
        assertEquals("make_spreadsheet", first("excel"))
        assertEquals("make_spreadsheet", first("spreadsheet xlsx"))
        assertEquals("make_spreadsheet", first("cədvəl"))
    }

    @Test
    fun writeTextFileRefusesOfficeExt() {
        val routes = mapOf(
            "report.docx" to "make_document", "old.doc" to "make_document", "a.PDF" to "make_document",
            "deck.pptx" to "make_slides", "deck.ppt" to "make_slides",
            "book.xlsx" to "make_spreadsheet", "book.xls" to "make_spreadsheet",
        )
        for ((name, tool) in routes) {
            val target = File(tmp.root, name)
            val result = runBlocking {
                writeTextFileTool(app).execute(
                    kotlinx.serialization.json.buildJsonObject {
                        put("path", kotlinx.serialization.json.JsonPrimitive(target.path))
                        put("content", kotlinx.serialization.json.JsonPrimitive("# Not a real $name"))
                    },
                ).filterIsInstance<UIMessagePart.Text>().single().text
            }
            val json = Json.parseToJsonElement(result).jsonObject
            assertEquals(name, "wrong_tool", json["error"]?.jsonPrimitive?.content)
            assertTrue(name, json["detail"]!!.jsonPrimitive.content.contains(tool))
            assertFalse("$name was not written", target.exists())
        }
        // Plain text formats still write.
        val notes = File(tmp.root, "notes.md")
        runBlocking {
            writeTextFileTool(app).execute(
                kotlinx.serialization.json.buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(notes.path))
                    put("content", kotlinx.serialization.json.JsonPrimitive("# ok"))
                },
            )
        }
        assertEquals("# ok", notes.readBytes().decodeToString())
    }

    @Test
    fun `the prompt says which tool makes which file`() {
        val (stable, _) = SystemPromptBuilder().buildSections(assistantPrompt = "", toolPrompts = listOf("tools"))
        for (word in listOf("make_document", "make_slides", "make_spreadsheet", "Documents/Axon", "write_text_file")) {
            assertTrue(word, stable.contains(word))
        }
    }
}
