package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.subAgentResultModelText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: every member's result carries cheap evidence (the tools it ran, its searches and
 * the pages it read), so the lead can weigh a claim; a member that cites sources it never opened
 * is flagged "no sources read", in the envelope and in what the lead's model reads.
 */
class SubAgentEvidenceTest {

    private fun call(name: String, output: String? = "ok") = UIMessagePart.Tool(
        toolCallId = "$name-${output.hashCode()}",
        toolName = name,
        input = "{}",
        output = output?.let { listOf(UIMessagePart.Text(it)) }.orEmpty(),
    )

    private fun run(result: String) = SubAgentRun(
        id = "r1",
        parentChatId = "chat",
        parentAssistantId = "asst",
        label = "papers",
        task = "t",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = SubAgentStatus.SUCCEEDED,
        result = result,
        startedAtMs = 0L,
        finishedAtMs = 5_000L,
        teamId = "call-1",
    )

    @Test
    fun `evidence counts only what ran and worked`() {
        val messages = listOf(
            UIMessage.user("brief"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    call("update_plan"),
                    call("search_web"),
                    call("web_fetch"),
                    call("web_fetch", output = """{"error":"blocked"}"""),
                    call("scrape_web", output = null),
                ),
            ),
        )
        val evidence = SubAgentEvidence.of(messages)
        assertEquals(listOf("search_web", "web_fetch"), evidence.toolsUsed)
        assertEquals(1, evidence.searches)
        assertEquals(1, evidence.sourcesRead)
    }

    @Test
    fun `citing sources it never read is flagged`() {
        val searchedOnly = SubAgentEvidence(listOf("search_web"), searches = 3, sourcesRead = 0)
        assertTrue(searchedOnly.citesUnread("According to https://example.com/paper it works."))
        assertFalse("no source claimed, nothing to flag", searchedOnly.citesUnread("I could not find anything."))
        assertFalse("it read pages", SubAgentEvidence(listOf("web_fetch"), 1, 2).citesUnread("Sources: https://a, https://b"))
    }

    @Test
    fun `the envelope carries the evidence and the flag`() {
        val envelope = SubAgentTeam.envelope(
            "call-1",
            listOf(run("See https://arxiv.org/abs/2401.1 for details.")),
            mapOf("r1" to SubAgentEvidence(listOf("search_web"), searches = 2, sourcesRead = 0)),
            mapOf("r1" to "Scout"),
            waitAny = false,
            nowMs = 0L,
        )
        val member = envelope["members"]!!.jsonArray.single().jsonObject
        assertEquals(listOf("search_web"), (member["tools_used"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals("2", (member["searches"] as JsonPrimitive).content)
        assertEquals("0", (member["sources_read"] as JsonPrimitive).content)
        assertEquals("true", (member["no_sources_read"] as JsonPrimitive).content)

        val clean = SubAgentTeam.envelope("call-1", listOf(run("Nothing found.")), emptyMap(), emptyMap(), false, 0L)
        assertFalse(clean["members"]!!.jsonArray.single().jsonObject.containsKey("no_sources_read"))
    }

    @Test
    fun `the lead's model reads the evidence line of a background result`() {
        val part = SubAgentTeam.joinParts(
            listOf(run("See https://arxiv.org/abs/2401.1 for details.")),
            mapOf("r1" to SubAgentEvidence(listOf("search_web"), searches = 2, sourcesRead = 0)),
            mapOf("r1" to "Scout"),
            nowMs = 0L,
        ).single()
        val text = subAgentResultModelText(part)
        assertTrue(text, text.contains("Evidence: 2 searches, 0 pages read (search_web)."))
        assertTrue(text, text.contains("No sources read"))
        assertTrue("still labelled as a delegated run", text.contains("[Sub-agent papers — SUCCEEDED]"))
        assertTrue(text.contains("not a user message"))
        assertFalse(
            "a part without evidence reads as before",
            subAgentResultModelText(UIMessagePart.SubAgentResult("r", "l", "SUCCEEDED", result = "x")).contains("Evidence:"),
        )
    }

    @Test
    fun `a single foreground run reports its evidence too`() {
        val json = encodeRun(run("See https://x.org"), SubAgentEvidence(listOf("search_web"), 1, 0))
        assertEquals("true", (json["no_sources_read"] as JsonPrimitive).content)
        assertEquals("call-1", (json["team"] as JsonPrimitive).content)
        assertFalse("no evidence asked, none added", encodeRun(run("x")).containsKey("tools_used"))
    }
}
