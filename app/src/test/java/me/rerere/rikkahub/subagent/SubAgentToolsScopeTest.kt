package me.rerere.rikkahub.subagent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * subagent_list / get / cancel read the process-wide registry, so any assistant (and any
 * scheduled run, since they need no approval) could list every delegated task and its result -
 * incognito ones included - and cancel another conversation's work. They now see only the
 * calling assistant's runs; another assistant's run answers like a missing one.
 */
class SubAgentToolsScopeTest {

    private fun run(id: String, assistant: String) = SubAgentRun(
        id = id,
        parentChatId = "chat-$assistant",
        parentAssistantId = assistant,
        label = "label-$id",
        task = "secret task of $assistant",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
        maxTrips = SubAgentDefaults.DEFAULT_MAX_TRIPS,
        status = SubAgentStatus.RUNNING,
        startedAtMs = 1L,
    )

    private val registry = SubAgentRegistry().apply {
        addPending(run("run-a", "A"))
        addPending(run("run-b", "B"))
    }

    private suspend fun call(tool: me.rerere.ai.core.Tool, args: String) =
        tool.execute(Json.parseToJsonElement(args)).joinToString { it.toString() }

    @Test
    fun `an assistant lists only its own runs`() = runBlocking {
        val listed = call(subagentListTool(registry, callerAssistantId = "A"), "{}")
        assertTrue(listed, listed.contains("run-a"))
        assertFalse(listed, listed.contains("run-b"))
    }

    @Test
    fun `another assistant's run reads as unknown`() = runBlocking {
        val got = call(subagentGetTool(registry, callerAssistantId = "A"), """{"id":"run-b"}""")
        assertTrue(got, got.contains("unknown_id"))
        assertFalse(got, got.contains("secret task of B"))
    }

    @Test
    fun `another assistant's run cannot be cancelled`() = runBlocking {
        call(subagentCancelTool(registry, callerAssistantId = "A"), """{"id":"run-b"}""")
        assertEquals(SubAgentStatus.RUNNING, registry.get("run-b")?.status)
    }

    @Test
    fun `a caller with no assistant sees nothing`() = runBlocking {
        val listed = call(subagentListTool(registry, callerAssistantId = null), "{}")
        assertFalse(listed, listed.contains("run-a") || listed.contains("run-b"))
    }
}
