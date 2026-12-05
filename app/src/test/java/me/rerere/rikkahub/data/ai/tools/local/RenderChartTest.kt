package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.pages.chat.chartAsTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Charts in chat: what the model may draw, what it is told back, and how the chat shows it. */
class RenderChartTest {

    private fun invalid(json: String): String =
        (parseChart(json) as? ChartParse.Invalid)?.reason ?: error("expected invalid: $json")

    private val sales = """
        {"type":"bar","title":"Sales","categories":["Jan","Feb","Mar"],
         "series":[{"name":"Shop","values":[10,12,9]},{"name":"Web","values":[4,6,8]}]}
    """.trimIndent()

    @Test
    fun `a well formed chart parses`() {
        val spec = (parseChart(sales) as ChartParse.Ok).spec
        assertEquals("bar", spec.type)
        assertEquals(listOf("Shop", "Web"), spec.series.map { it.name })
    }

    @Test
    fun `bad charts are refused with a plain reason`() {
        assertTrue(invalid("""{"type":"radar","series":[{"values":[1]}]}""").contains("line, bar, stacked_bar, pie or scatter"))
        assertTrue(invalid("""{"type":"line","series":[]}""").contains("series"))
        assertTrue(invalid("""{"type":"bar","categories":["a","b"],"series":[{"values":[1]}]}""").contains("categories"))
        assertTrue(invalid("""{"type":"scatter","series":[{"values":[1,2]}]}""").contains("x"))
        assertTrue(invalid("""{"type":"line","series":[{"values":[1,"oops"]}]}""").isNotBlank())
        assertTrue(invalid("not json").isNotBlank())
        val seven = (1..7).joinToString(",") { """{"values":[1]}""" }
        assertTrue(invalid("""{"type":"line","series":[$seven]}""").contains("6"))
        val many = (1..1001).joinToString(",")
        assertTrue(invalid("""{"type":"line","series":[{"values":[$many]}]}""").contains("1,000"))
    }

    @Test
    fun `a value that is not a finite number is refused`() {
        val spec = ChartSpec(type = "line", series = listOf(ChartSeries(values = listOf(1.0, Double.NaN))))
        assertTrue(validateChart(spec)!!.contains("number"))
    }

    @Test
    fun `the model is told the chart was shown, or why not`() = runBlocking {
        val ok = renderChartTool().execute(Json.parseToJsonElement(sales))
        val okJson = Json.parseToJsonElement((ok.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("true", okJson["shown"]!!.jsonPrimitive.content)
        val bad = renderChartTool().execute(Json.parseToJsonElement("""{"type":"pie","series":[]}"""))
        val badJson = Json.parseToJsonElement((bad.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("invalid_chart", badJson["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a drawn chart sits in the message like an image, not folded into the steps`() {
        val chart = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = RENDER_CHART_TOOL,
            input = sales,
            output = listOf(UIMessagePart.Text("""{"shown":true}""")),
        )
        val blocks = listOf(UIMessagePart.Text("Here it is"), chart, UIMessagePart.Text("Sales rose.")).groupMessageParts(foldNarration = true)
        assertTrue(blocks.all { it is MessagePartBlock.ContentBlock })
        assertTrue(blocks.any { (it as MessagePartBlock.ContentBlock).part === chart })
    }

    @Test
    fun `screen readers and exports get the numbers as a table`() {
        val spec = (parseChart(sales) as ChartParse.Ok).spec
        val summary = chartSummary(spec)
        assertTrue(summary, summary.contains("Sales") && summary.contains("Jan 10") && summary.contains("Web"))
        val table = chartMarkdownTable(spec)
        assertTrue(table, table.contains("|  | Shop | Web |") && table.contains("| Feb | 12 | 6 |"))
        val chart = UIMessagePart.Tool(toolCallId = "c1", toolName = RENDER_CHART_TOOL, input = sales)
        val exported = chart.chartAsTable()
        assertTrue(exported is UIMessagePart.Text && exported.text.contains("| Mar | 9 | 8 |"))
    }

    // ---- D11: pie and stacked bar; save_png through the document engine ----

    @Test
    fun `pie and stacked_bar charts are validated`() {
        assertTrue(parseChart("""{"type":"pie","categories":["Rent","Food"],"series":[{"values":[1200,450]}]}""") is ChartParse.Ok)
        assertTrue(parseChart("""{"type":"stacked_bar","categories":["Q1","Q2"],"series":[{"values":[1,2]},{"values":[3,4]}]}""") is ChartParse.Ok)
        assertTrue(invalid("""{"type":"pie","series":[{"values":[1]}]}""").contains("category per slice"))
        assertTrue(invalid("""{"type":"pie","categories":["a","b"],"series":[{"values":[1,2]},{"values":[3,4]}]}""").contains("one series"))
        assertTrue(invalid("""{"type":"pie","categories":["a","b"],"series":[{"values":[1,-2]}]}""").contains("negative"))
        assertTrue(invalid("""{"type":"pie","categories":["a","b"],"series":[{"values":[0,0]}]}""").contains("above zero"))
        assertTrue(invalid("""{"type":"stacked_bar","categories":["a"],"series":[{"values":[1,2]}]}""").contains("categories"))
    }

    private class FakeRenderer : me.rerere.rikkahub.data.documents.DocumentRenderer {
        val specs = mutableListOf<String>()
        override suspend fun render(format: me.rerere.rikkahub.data.documents.DocFormat, specJson: String, title: String): ByteArray {
            specs += specJson
            return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        }
    }

    /** A chart saver over temp Axon folders, a fake engine and a counting quota. */
    private inner class SaverRig {
        val tmp: java.io.File = kotlin.io.path.createTempDirectory("charts").toFile()
        val pictures = java.io.File(tmp, "Pictures/Axon").apply { mkdirs() }
        val documents = java.io.File(tmp, "Documents/Axon").apply { mkdirs() }
        val dcim = java.io.File(tmp, "DCIM").apply { mkdirs() }
        val renderer = FakeRenderer()
        var used = 0
        val saved = mutableListOf<Pair<String, String>>()
        val saver = ChartPngSaver(
            renderer = renderer,
            quota = object : DocMakerQuota {
                override fun usedToday(nowMs: Long) = used
                override fun tryReserve(nowMs: Long): Boolean = (used < DOC_MAKERS_DAILY_CAP).also { if (it) used++ }
                override fun release(nowMs: Long) { used-- }
            },
            roots = {
                mapOf(
                    pictures.canonicalPath.replace('\\', '/') to "Pictures/Axon",
                    documents.canonicalPath.replace('\\', '/') to "Documents/Axon",
                )
            },
            save = { dir, name, bytes ->
                saved += dir to name
                me.rerere.rikkahub.data.documents.SavedDocument("/storage/emulated/0/$dir/${name.removeSuffix(".png")}.png", "content://media/1", "image/png", bytes.size.toLong())
            },
        )

        /** His in-app chat: a conversation, not headless, no app-written turn. */
        val inApp = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(callerConversationId = kotlin.uuid.Uuid.random().toString())

        fun call(savePng: String, invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext = inApp) = runBlocking {
            val args = Json.parseToJsonElement(sales.dropLast(1) + ""","save_png":${Json.encodeToString(kotlinx.serialization.json.JsonPrimitive(savePng))}}""")
            Json.parseToJsonElement((renderChartTool(saver, invocation).execute(args).single() as UIMessagePart.Text).text).jsonObject
        }
    }

    @Test
    fun saveChartOnlyInTurnsHeIsPresentFor() {
        val rig = SaverRig()
        val ctx = { id: kotlin.uuid.Uuid, headless: Boolean -> me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(callerConversationId = id.toString(), isHeadless = headless, isOwnerChannel = headless) }
        // A Telegram group (or another person's chat): headless, an "owner channel" for approvals, not his DM.
        val group = ctx(kotlin.uuid.Uuid.random(), true)
        // A turn the app wrote (the room standup).
        val appTurnId = kotlin.uuid.Uuid.random()
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.beginAppTurn(appTurnId)
        try {
            for ((label, invocation) in listOf(
                "a group chat" to group,
                "an app-written turn" to ctx(appTurnId, false),
                "no context" to me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
            )) {
                val result = rig.call("x.png", invocation)
                assertEquals(label, "not_present", result["save_error"]?.jsonPrimitive?.content)
                assertEquals(label, "Only the owner can save charts, in the app or in their own Telegram chat.", result["save_detail"]?.jsonPrimitive?.content)
                assertEquals("the chart is still shown", "true", result["shown"]!!.jsonPrimitive.content)
            }
        } finally {
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.endAppTurn(appTurnId)
        }
        assertTrue("nothing drawn", rig.renderer.specs.isEmpty())
        assertTrue("nothing saved", rig.saved.isEmpty())
        assertEquals("quota unchanged", 0, rig.used)

        // His own private chat with the bot, and his in-app chat, still save.
        val ownerChatId = kotlin.uuid.Uuid.random()
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(ownerChatId)
        assertTrue(rig.call("mine.png", ctx(ownerChatId, true))["saved"] != null)
        assertTrue(rig.call("app.png")["saved"] != null)
        assertEquals(2, rig.used)
    }

    @Test
    fun renderChartSavePngRefusesOutsideAllowedRoots() = runBlocking {
        val rig = SaverRig()
        val pictures = rig.pictures
        val dcim = rig.dcim
        val renderer = rig.renderer
        val saved = rig.saved
        fun call(savePng: String) = rig.call(savePng)

        val refused = listOf(
            java.io.File(dcim, "x.png").path,
            java.io.File(pictures, "../../DCIM/y.png").path,
            java.io.File(pictures, "sub/z.png").path,
            "/proc/self/fd/1",
        )
        for (path in refused) {
            val result = call(path)
            assertEquals(path, "save_png_refused", result["save_error"]?.jsonPrimitive?.content)
            assertEquals("the chart is still shown", "true", result["shown"]!!.jsonPrimitive.content)
        }
        assertTrue("nothing drawn or saved for a refused path", renderer.specs.isEmpty() && saved.isEmpty())

        val inPictures = call(java.io.File(pictures, "Satış.png").path)
        assertEquals("/storage/emulated/0/Pictures/Axon/Satış.png", inPictures["saved"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        val bare = call("sales chart")
        assertEquals("Pictures/Axon" to "sales chart", saved.last())
        assertEquals("true", bare["shown"]!!.jsonPrimitive.content)
        assertEquals(listOf("Pictures/Axon" to "Satış.png", "Pictures/Axon" to "sales chart"), saved)
        assertTrue(renderer.specs.first().contains("\"kind\":\"chart_png\""))
        assertEquals(2, rig.used)

        // The saved picture gets a chip under the reply.
        val part = UIMessagePart.Tool(toolCallId = "c", toolName = RENDER_CHART_TOOL, input = sales, output = listOf(UIMessagePart.Text(inPictures.toString())))
        assertEquals(listOf("/storage/emulated/0/Pictures/Axon/Satış.png"), me.rerere.rikkahub.data.documents.madeFilesOf(listOf(part)).map { it.path })
    }
}
