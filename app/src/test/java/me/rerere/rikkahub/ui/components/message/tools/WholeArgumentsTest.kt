package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduleShape
import me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The card lists whole every argument its own lines do not show in full, whatever its length. */
class WholeArgumentsTest {

    private val none = emptyList<Pair<String, String>>()

    private fun args(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    private fun one(key: String, value: String) = buildJsonObject { put(key, JsonPrimitive(value)) }

    /** What the card lists under the sentence it asks [tool]'s call in, as the card itself decides it. */
    private fun under(tool: String, json: String): List<Pair<String, String>> {
        val sentence = approvalSentence(tool, args(json))
        return wholeArguments(args(json), if (sentence.keyArgs != null) CardLine.Arguments else CardLine.Sentence(sentence.says))
    }

    @Test
    fun `a short argument the sentence leaves out is listed`() {
        assertEquals(
            listOf("content" to "rm notes"),
            under("write_text_file", """{"path":"/sdcard/a.txt","content":"rm notes","append":false,"overwrite":true}"""),
        )
        assertEquals("the path holds the same word", listOf("content" to "notes"), under("write_text_file", """{"path":"/sdcard/notes.txt","content":"notes"}"""))
        val post = under("web_fetch", """{"url":"http://nas.lan:8123/api/lock","method":"POST","body":"{\"entity\":\"lock.door\"}","headers":{"X-Mode":"on"}}""")
        assertEquals("""{"entity":"lock.door"}""", post.toMap()["body"])
        assertEquals("http://nas.lan:8123/api/lock", post.toMap()["url"])
        assertTrue("X-Mode" in post.toMap().getValue("headers"))
        assertFalse("the sentence says POST", "method" in post.toMap())
        val job = under("schedule_job", """{"name":"Mail","mode":"llm","prompt":"Check it","cron_expression":"0 9 * * *","max_runs":5,"ask_policy":"ask","deliver_to":"telegram"}""").toMap()
        assertEquals(setOf("mode", "prompt", "cron expression", "max runs", "ask policy", "deliver to"), job.keys)
    }

    @Test
    fun `what the sentence says, and a plain false, are not repeated`() {
        assertEquals(none, under("send_sms", """{"recipient":"+994501112233","body":"On my way"}"""))
        assertEquals(none, under("delete_job", """{"id":"3f2a-11"}"""))
        assertEquals(none, under("tap", """{"x":540,"y":1820,"wait":false}"""))
        assertEquals(none, under("tap", """{"nx":500,"ny":900}"""))
        assertEquals(none, under("web_fetch", """{"url":"https://example.com","method":"get","raw":null}"""))
        assertEquals("a true is not nothing", listOf("full" to "true"), wholeArguments(args("""{"full":true}"""), CardLine.Sentence(emptySet())))
    }

    @Test
    fun `an argument the line has no room for is listed, a false one too`() {
        assertEquals(
            listOf("count" to "12", "confirm" to "false"),
            under("mcp__shop__order", """{"shop":"corner","item":"bread","size":"big","count":12,"confirm":false}"""),
        )
        assertEquals(listOf("note" to ""), under("mcp__shop__order", """{"shop":"corner","note":""}"""))
    }

    @Test
    fun `a renderer's own title says what stands in it, once`() {
        fun card(title: String, json: String) = wholeArguments(args(json), CardLine.Words(title))
        assertEquals(none, card("Search web: cats", """{"query":"cats"}"""))
        assertEquals(listOf("content" to "Likes tea"), card("Create memory?", """{"action":"create","content":"Likes tea"}"""))
        assertEquals("a number may stand there by chance", listOf("id" to "3"), card("Update memory 3?", """{"id":3}"""))
        assertEquals(listOf("text" to "notes"), card("Write file: notes.txt", """{"path":"notes.txt","text":"notes"}"""))
        assertEquals("part of a word is not the word", listOf("query" to "cat"), card("Search web: cats", """{"query":"cat"}"""))
    }

    @Test
    fun `a long or many-line argument is whole, under its readable name, also when the sentence holds it`() {
        val long = "word ".repeat(12).trim()
        assertEquals(listOf("body" to long), under("send_sms", """{"recipient":"+994501112233","body":"$long"}"""))
        assertEquals(listOf("source label" to "a\nb"), wholeArguments(one("source_label", "a\nb"), CardLine.Arguments))
        val huge = "word ".repeat(4_001)
        assertEquals(listOf("content" to huge), wholeArguments(one("content", huge), CardLine.Arguments))
    }

    @Test
    fun `hidden characters are written out, in a short argument and in a name too`() {
        val zwsp = 0x200B.toChar()
        assertEquals(listOf("to" to "a⟨U+200B⟩b"), wholeArguments(one("to", "a${zwsp}b"), CardLine.Arguments))
        assertEquals("t⟨U+200B⟩o", wholeArguments(one("t${zwsp}o", "x".repeat(50)), CardLine.Arguments).single().first)
    }

    @Test
    fun `nested arguments are whole and secrets stay masked`() {
        val shown = wholeArguments(
            args("""{"api_key":"${"k".repeat(60)}","headers":{"Authorization":"Bearer abcdefgh","Accept":"text/plain"},"ids":["a","b"]}"""),
            CardLine.Sentence(emptySet()),
        ).toMap()
        assertEquals("***", shown["api key"])
        assertTrue("***" in shown.getValue("headers") && "text/plain" in shown.getValue("headers"))
        assertFalse(shown.values.any { "abcdefgh" in it || "kkkk" in it })
        assertTrue("\"b\"" in shown.getValue("ids"))
    }

    @Test
    fun `a workflow's values are masked by its own list as well`() {
        val masked = WorkflowApprovalRenderer.redact(args("""{"definition":{"actions":[{"args":{"signature":"s-123","x":"plain"}}]}}""")).toString()
        assertFalse(masked, "s-123" in masked)
        assertTrue(masked, "plain" in masked)
    }

    @Test
    fun `a time in milliseconds is readable, and a job's schedule is found`() {
        val at = wholeArguments(args("""{"at_unix_ms":1766480400000}"""), CardLine.Sentence(emptySet())).single().second
        assertTrue(at, at.startsWith("1766480400000 (") && "2025" in at)
        assertEquals(ScheduleShape.DailyAt("09:00"), jobScheduleOf("schedule_job", args("""{"schedule_type":"cron","cron_expression":"0 9 * * *"}""")))
        assertEquals(ScheduleShape.OnceAt(1766480400000), jobScheduleOf("edit_job", args("""{"id":"j","at_unix_ms":1766480400000}""")))
        assertNull("an edit that leaves the time alone", jobScheduleOf("edit_job", args("""{"id":"j","name":"x"}""")))
        assertNull(jobScheduleOf("delete_job", args("""{"cron_expression":"0 9 * * *"}""")))
    }
}
