package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.PlanStatus
import me.rerere.rikkahub.data.ai.turnPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The plan card shows the model's own task list, not a step counter. */
class UpdatePlanToolTest {

    private val args = """{"plan":[{"step":"Open Chrome","status":"done"},{"step":"Search flights","status":"in_progress"},{"step":"Book","status":"pending"}]}"""

    private fun call(input: String, output: String = "Plan updated") = UIMessagePart.Tool(
        toolCallId = "p" + input.hashCode(),
        toolName = UPDATE_PLAN_TOOL_NAME,
        input = input,
        output = listOf(UIMessagePart.Text(output)),
    )

    private val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("book me a flight")))

    @Test
    fun `the tool accepts a plan and reports progress`() = runBlocking {
        val out = updatePlanTool().execute(Json.parseToJsonElement(args))
        val text = (out.single() as UIMessagePart.Text).text
        assertEquals("Plan updated: 1/3 done. Now: Search flights", text)
    }

    @Test
    fun `a bad plan is an error the model can fix`() = runBlocking {
        val out = updatePlanTool().execute(Json.parseToJsonElement("""{"plan":[{"step":"x","status":"maybe"}]}"""))
        assertTrue((out.single() as UIMessagePart.Text).text.contains("invalid_plan"))
        assertNull(parseUpdatePlan(Json.parseToJsonElement("""{"plan":[]}""")))
    }

    @Test
    fun `the latest successful call this turn is the plan`() {
        val newer = args.replace("\"in_progress\"", "\"done\"")
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call(args), UIMessagePart.Text("..."), call(newer)))
        val plan = turnPlan(listOf(user, reply), seed = null)!!
        assertEquals(listOf(PlanStatus.DONE, PlanStatus.DONE, PlanStatus.PENDING), plan.statuses)
    }

    @Test
    fun `a failed call is ignored and an earlier turn's plan is not reused`() {
        val failed = call(args, output = """{"error":"invalid_plan"}""")
        val earlier = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call(args)))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(failed))
        assertNull(turnPlan(listOf(earlier, user, reply), seed = null))
    }

    @Test
    fun `without a call the planning draft shows as all pending`() {
        val plan = turnPlan(listOf(user), seed = listOf("a", "b"))!!
        assertEquals(listOf(PlanStatus.PENDING, PlanStatus.PENDING), plan.statuses)
        assertNull(turnPlan(listOf(user), seed = emptyList()))
    }
}
