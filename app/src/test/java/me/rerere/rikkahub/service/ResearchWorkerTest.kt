package me.rerere.rikkahub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R3.2 - what a background run carries in and posts back. */
class ResearchWorkerTest {

    private val request = ResearchRequest(
        runUid = "1234abcd-0000-0000-0000-000000000000",
        question = "Compare heat pumps and gas boilers",
        maxSources = 20,
        deep = true,
        conversationId = "conv-1",
        preferredModelId = null,
        startedAt = 42L,
    )

    @Test
    fun `the request survives the trip through the work's input data`() {
        assertEquals(request, ResearchWork.request(ResearchWork.inputData(request)))
    }

    @Test
    fun `a finished run posts the research card followed by the report`() {
        val result = ResearchResult(
            status = ResearchResult.STATUS_SUCCEEDED,
            reportMd = "## Answer\nHeat pumps win. [citation,a.com](ab12cd)",
            sources = listOf(ResearchSource("ab12cd", "A", "https://a.com/1", "a.com")),
        )
        val message = researchReportMessage(request, result)
        assertEquals(MessageRole.ASSISTANT, message.role)
        val tool = message.parts[0] as UIMessagePart.Tool
        assertEquals("deep_research", tool.toolName)
        assertTrue(tool.isExecuted)
        val envelope = Json.parseToJsonElement((tool.output.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("succeeded", envelope["status"]!!.jsonPrimitive.content)
        assertEquals(request.runUid, envelope["run_id"]!!.jsonPrimitive.content)
        assertEquals("deep", tool.inputAsJson().jsonObject["depth"]!!.jsonPrimitive.content)
        assertEquals(WEB_REPORT_NOTE + "## Answer\nHeat pumps win.", (message.parts[1] as UIMessagePart.Text).text)
    }

    @Test
    fun `the posted report reads without citation chips, links or source lists`() {
        // The owner wants the report in the chat as plain reading; the research card above it
        // keeps every source with its link.
        val result = ResearchResult(
            status = ResearchResult.STATUS_SUCCEEDED,
            reportMd = "## Answer\nLorenz died in 1985 [citation,a.example](ab12cd)[citation,b.example](cd34ef). " +
                "The [death record](https://b.example/x) agrees, see https://c.example/y for more.\n\n" +
                "## Claim map\n- **Consensus** (90%) Lorenz died in 1985. [citation,a.example](ab12cd)\n\n" +
                "_Not opened: c.example. Claims citing these rest on search snippets at most._",
            sources = listOf(ResearchSource("ab12cd", "A", "https://a.example/1", "a.example")),
        )
        val message = researchReportMessage(request, result)
        val text = (message.parts[1] as UIMessagePart.Text).text

        assertTrue(text, "[citation," !in text && "http" !in text && "Not opened" !in text)
        assertTrue(text, text.contains("Lorenz died in 1985. The death record agrees"))
        assertTrue(text, text.contains("- **Consensus** (90%) Lorenz died in 1985."))
        val card = ((message.parts[0] as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text
        assertTrue(card.contains("https://a.example/1"))
    }

    @Test
    fun `a report cut short keeps its answer but not the list of gathered links`() {
        val result = ResearchResult(
            status = ResearchResult.STATUS_PARTIAL,
            reportMd = "## Answer\nThe research budget ran out.\n\n## Sources gathered\n- [Page A](https://a.example/1) — a.example\n" +
                "- [Page B](https://b.example/2) — b.example\n\nQuestion: q\n",
            sources = emptyList(),
        )
        val text = (researchReportMessage(request, result).parts[1] as UIMessagePart.Text).text

        assertTrue(text, text.contains("The research budget ran out."))
        assertTrue(text, "Sources gathered" !in text && "Page A" !in text && "http" !in text)
    }

    @Test
    fun `a run without a report says so instead of posting nothing`() {
        val result = ResearchResult(status = ResearchResult.STATUS_FAILED, reportMd = "", sources = emptyList(), error = "no_sources")
        val text = (researchReportMessage(request, result).parts[1] as UIMessagePart.Text).text
        assertTrue(text.contains("no_sources"))
        assertTrue(text.contains(request.question))
    }

    @Test
    fun `a run that dies of any error still comes back as a failed run with the reason`() = kotlinx.coroutines.runBlocking {
        // The research code failed to load on the phone (a regex Android rejects), which is an
        // Error, not an Exception: it escaped the worker's catch, so nothing was posted to the
        // chat and no "failed" notification came. The owner saw nothing at all.
        val result = researchOrFailure {
            throw ExceptionInInitializerError(java.util.regex.PatternSyntaxException("bad", "x}", 1))
        }
        assertEquals(ResearchResult.STATUS_FAILED, result.status)
        assertTrue(result.error.orEmpty(), result.error.orEmpty().contains("ExceptionInInitializerError"))
    }

    @Test
    fun `a stopped run is not turned into a failure`() {
        var rethrown = false
        try {
            kotlinx.coroutines.runBlocking { researchOrFailure { throw kotlinx.coroutines.CancellationException("stopped") } }
        } catch (_: kotlinx.coroutines.CancellationException) {
            rethrown = true
        }
        assertTrue(rethrown)
    }
}
