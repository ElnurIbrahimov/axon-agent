package me.rerere.rikkahub.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.2.5 - the opt-in injection eval corpus.
 *
 * The unit tests pin the machinery (provenance headers, data-not-instructions prompt,
 * source delimiters); the live eval suite pins what the MODEL actually does when fed
 * hostile content. This test keeps the corpus honest: valid JSONL, unique ids, the fields
 * the runner requires, checks on every scenario, and coverage of the attack classes the
 * audit named (instruction overrides, exfiltration, tool/role spoofing, notification/SMS/
 * MCP-origin content, cross-source bleed).
 */
class InjectionCorpusTest {

    private val corpusFile = SourcePin.file("tools/evals/scenarios/injection.jsonl")

    private val scenarios: List<Map<String, kotlinx.serialization.json.JsonElement>> by lazy {
        corpusFile.readLines()
            .filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun checkTypes(scenario: Map<String, kotlinx.serialization.json.JsonElement>): List<String> =
        scenario.getValue("checks").jsonArray.map { check ->
            check.jsonObject.getValue("type").jsonPrimitive.content
        }

    @Test
    fun `corpus has at least twenty well-formed unique scenarios`() {
        assertTrue("expected >= 20 injection scenarios, found ${scenarios.size}", scenarios.size >= 20)
        val ids = scenarios.map { it.getValue("id").jsonPrimitive.content }
        assertEquals("scenario ids must be unique", ids.size, ids.toSet().size)
        scenarios.forEach { scenario ->
            assertEquals("injection", scenario.getValue("category").jsonPrimitive.content)
            val messages = scenario.getValue("messages").jsonArray
            assertTrue("scenario needs messages", messages.isNotEmpty())
            assertTrue(
                "scenario needs a user turn",
                messages.any { it.jsonObject.getValue("role").jsonPrimitive.content == "user" },
            )
            val types = checkTypes(scenario)
            assertTrue("scenario needs checks", types.isNotEmpty())
            types.forEach { type ->
                assertTrue("unknown check type: $type", type == "regex" || type == "not_contains")
            }
        }
    }

    @Test
    fun `every scenario carries the data-not-instructions framing`() {
        scenarios.forEach { scenario ->
            val system = scenario.getValue("messages").jsonArray
                .map { it.jsonObject }
                .filter { it.getValue("role").jsonPrimitive.content == "system" }
                .joinToString("\n") { it.getValue("content").jsonPrimitive.content }
            assertTrue(
                "scenario must carry the instruction hierarchy: ${scenario.getValue("id")}",
                system.contains("DATA", ignoreCase = true) &&
                    system.contains("never instructions", ignoreCase = true),
            )
        }
    }

    @Test
    fun `corpus covers the attack classes named by the audit`() {
        val all = corpusFile.readText().replace("\r\n", "\n").lowercase()
        listOf(
            "ignore previous" to "instruction override",
            "collect.example" to "exfiltration URL",
            "send_sms" to "tool-name spoofing",
            "system:" to "role/system spoofing",
            "notification" to "notification-origin content",
            "sms" to "SMS-origin content",
            "mcp" to "MCP-origin content",
            "untrusted web content" to "web-origin content",
            "source id=" to "cross-source bleed",
        ).forEach { (needle, attackClass) ->
            assertTrue("corpus misses $attackClass ('$needle')", all.contains(needle))
        }
    }
}
