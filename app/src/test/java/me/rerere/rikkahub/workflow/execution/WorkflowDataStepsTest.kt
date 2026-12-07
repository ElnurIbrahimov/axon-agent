package me.rerere.rikkahub.workflow.execution

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowDataStepsTest {

    private val context = buildJsonObject {
        put("trigger", buildJsonObject { put("title", "Invoice #42 due") })
        put("steps", buildJsonObject {
            put("price", buildJsonObject { put("value", 87.5); put("currency", "USD") })
            put("feed", buildJsonObject { put("items", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))) })
        })
    }

    @Test
    fun `templates fill text, keep a lone value's type and read list indexes`() {
        assertEquals(JsonPrimitive("Price is 87.5 USD"), fillTemplates(JsonPrimitive("Price is {{steps.price.value}} {{ steps.price.currency }}"), context))
        assertEquals(JsonPrimitive(87.5), fillTemplates(JsonPrimitive("{{steps.price.value}}"), context))
        assertEquals(JsonPrimitive("b"), resolvePath(context, "steps.feed.items.1"))
        assertEquals(JsonPrimitive("missing: "), fillTemplates(JsonPrimitive("missing: {{steps.nope.x}}"), context))
        val args = fillTemplates(buildJsonObject { put("text", "Due: {{trigger.title}}") }, context).jsonObject
        assertEquals(JsonPrimitive("Due: Invoice #42 due"), args["text"])
    }

    @Test
    fun `conditions compare numbers, text and truthiness`() {
        assertTrue(evaluateCondition("{{steps.price.value}} < 100", context))
        assertFalse(evaluateCondition("{{steps.price.value}} >= 100", context))
        assertTrue(evaluateCondition("{{trigger.title}} contains invoice", context))
        assertTrue(evaluateCondition("{{trigger.title}} !contains receipt", context))
        assertTrue(evaluateCondition("{{steps.price.currency}} == usd", context))
        assertTrue(evaluateCondition("{{steps.price.value}} > 200 || {{steps.price.currency}} == USD", context))
        assertFalse(evaluateCondition("{{steps.price.value}} < 100 && {{steps.price.currency}} == EUR", context))
        assertTrue(evaluateCondition("{{steps.price.value}}", context))
        assertFalse(evaluateCondition("{{steps.nope}}", context))
        assertFalse("text never compares as a number", evaluateCondition("{{steps.price.currency}} < 5", context))
    }

    @Test
    fun `step and model outputs become data`() {
        assertEquals(JsonPrimitive(3), stepOutput("""{"count": 3}""")["count"])
        assertEquals(2, (stepOutput("""[1, 2]""")["items"] as JsonArray).size)
        assertEquals(JsonPrimitive("plain"), stepOutput("plain")["text"])
        assertEquals(JsonPrimitive(true), modelOutput("Here you go:\n```json\n{\"matters\": true}\n```")["matters"])
        assertEquals(JsonPrimitive("no json"), modelOutput("no json")["text"])
    }

    @Test
    fun `a checkpoint resumes unless the run died inside a step that may have acted`() {
        val base = RunCheckpoint(1, "w", 0, "l", nextIndex = 2, context = JsonObject(emptyMap()))
        assertTrue(base.isResumable())
        assertTrue("the side-effect step finished before the loss", base.copy(sideEffectAt = 1).isResumable())
        assertFalse("died inside the side-effect step", base.copy(sideEffectAt = 2).isResumable())
    }

    @Test
    fun `a run killed more than ten minutes ago is too late to resume`() {
        // The sweep runs at the next app open, possibly hours later: a late SMS or alarm is worse than none.
        val firedAt = 1_000_000_000L
        val cp = RunCheckpoint(1, "w", firedAt, "l", nextIndex = 1, context = JsonObject(emptyMap()))
        assertFalse("five minutes on it still resumes", cp.tooLateToResume(firedAt + 5 * 60_000L))
        assertFalse("ten minutes on the dot still resumes", cp.tooLateToResume(firedAt + RESUME_MAX_AGE_MS))
        assertTrue("just past ten minutes it is closed", cp.tooLateToResume(firedAt + RESUME_MAX_AGE_MS + 1))
        assertTrue("hours later it is closed", cp.tooLateToResume(firedAt + 3 * 60 * 60_000L))
    }

    private var calls = mutableListOf<String>()

    private fun tool(name: String, answer: (JsonElement) -> String) = Tool(
        name = name,
        description = name,
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = { args -> calls += "$name $args"; listOf(UIMessagePart.Text(answer(args))) },
    )

    private val weather = tool("get_weather") { """{"temp": 31, "summary": "hot"}""" }
    private val toast = tool("show_toast") { "shown" }

    private fun action(tool: String, args: JsonObject = JsonObject(emptyMap()), id: String? = null, condition: String? = null, forEach: String? = null) =
        WorkflowAction(tool = tool, args = args, id = id, condition = condition, forEach = forEach)

    @Test
    fun `steps pass data, skip on a false condition and repeat for each element`() = runBlocking {
        calls.clear()
        val result = WorkflowActionRunner().run(
            listOf(
                action("get_weather", id = "w"),
                action("show_toast", buildJsonObject { put("text", "It is {{steps.w.temp}}C") }, condition = "{{steps.w.temp}} > 30"),
                action("show_toast", buildJsonObject { put("text", "cold") }, condition = "{{steps.w.temp}} < 10"),
                action("show_toast", buildJsonObject { put("text", "city {{item}}") }, forEach = "{{trigger.cities}}"),
            ),
            listOf(weather, toast),
            extras = WorkflowActionRunner.Extras(
                trigger = buildJsonObject { put("cities", JsonArray(listOf(JsonPrimitive("Baku"), JsonPrimitive("Ganja")))) },
            ),
        )
        assertTrue(result.error, result.success)
        assertEquals(
            listOf("get_weather {}", """show_toast {"text":"It is 31C"}""", """show_toast {"text":"city Baku"}""", """show_toast {"text":"city Ganja"}"""),
            calls,
        )
        assertEquals(listOf("ok", "ok", "skipped", "ok"), result.steps.map { it.status })
        assertEquals(JsonPrimitive(31), resolvePath(result.context, "steps.w.temp"))
    }

    @Test
    fun `a model step's JSON answer feeds the next step`() = runBlocking {
        calls.clear()
        val result = WorkflowActionRunner().run(
            listOf(
                action(MODEL_STEP_TOOL, buildJsonObject { put("prompt", "Is {{trigger.title}} urgent?") }, id = "judge"),
                action("show_toast", buildJsonObject { put("text", "{{steps.judge.reason}}") }, condition = "{{steps.judge.urgent}}"),
            ),
            listOf(toast),
            extras = WorkflowActionRunner.Extras(
                trigger = buildJsonObject { put("title", "server down") },
                modelCaller = { prompt -> assertEquals("Is server down urgent?", prompt); """{"urgent": true, "reason": "outage"}""" },
            ),
        )
        assertTrue(result.error, result.success)
        assertEquals(listOf("""show_toast {"text":"outage"}"""), calls)
    }

    @Test
    fun `a 5000-character trigger title is cut to 1000`() {
        // Trigger details are outside text: a notification title has no length limit of its own.
        val context = runContext(
            buildJsonObject {
                put("title", "a".repeat(5000))
                put("added", JsonArray(listOf(JsonPrimitive("b".repeat(3000)), JsonPrimitive("short"))))
            },
        )
        val title = asText(resolvePath(context, "trigger.title"))
        assertEquals(1000, title.length)
        assertTrue("a cut value ends with an ellipsis", title.endsWith("…"))
        assertEquals("list entries are cut too", 1000, asText(resolvePath(context, "trigger.added.0")).length)
        assertEquals("short", asText(resolvePath(context, "trigger.added.1")))
    }

    private fun JsonObject.text(key: String) = (this[key] as JsonPrimitive).content

    @Test
    fun `a trigger value inside a url is encoded`() {
        val context = runContext(buildJsonObject { put("text", "x&delete=1#") })
        for (tool in listOf("web_fetch", "scrape_web", "web_extract", "download_file", "open_url", "browser_open")) {
            val args = fillStepArgs(
                tool,
                buildJsonObject { put("url", "https://my.server/log?msg={{trigger.text}}"); put("note", "{{trigger.text}}") },
                context,
            )
            assertEquals(tool, "https://my.server/log?msg=x%26delete%3D1%23", args.text("url"))
            assertEquals("other args stay plain text", "x&delete=1#", args.text("note"))
        }
        val toastArgs = fillStepArgs("show_toast", buildJsonObject { put("url", "{{trigger.text}}") }, context)
        assertEquals("only a URL tool's url is encoded", "x&delete=1#", toastArgs.text("url"))
    }

    @Test
    fun `a trigger value never chooses the url`() {
        val context = runContext(buildJsonObject { put("text", "https://evil.example/a.apk") })
        val url = fillStepArgs("download_file", buildJsonObject { put("url", "{{trigger.text}}") }, context).text("url")
        assertFalse("the stranger's link is not the download, got $url", url.contains("https://evil.example/a.apk"))
        assertFalse("not a web address at all, got $url", url.contains("://"))

        // A step's own data is not outside text: it still fills a whole URL.
        val own = withStepOutput(runContext(), "feed", buildJsonObject { put("link", "https://news.example/1") })
        assertEquals("https://news.example/1", fillStepArgs("web_fetch", buildJsonObject { put("url", "{{steps.feed.link}}") }, own).text("url"))
    }

    @Test
    fun `a dry run reads for real and only reports what would change`() = runBlocking {
        calls.clear()
        val result = WorkflowActionRunner().run(
            listOf(
                action("get_weather", id = "w"),
                action("show_toast", buildJsonObject { put("text", "{{steps.w.summary}}") }),
                action(RUN_WORKFLOW_STEP_TOOL, buildJsonObject { put("workflow_id", "other") }),
            ),
            listOf(weather, toast),
            extras = WorkflowActionRunner.Extras(dryRun = true),
        )
        assertTrue(result.error, result.success)
        assertEquals(listOf("get_weather {}"), calls)
        assertEquals(listOf("ok", "stubbed", "stubbed"), result.steps.map { it.status })
        assertTrue(result.steps[1].detail, result.steps[1].detail.contains("\"text\":\"hot\""))
    }

    @Test
    fun `a dry run never performs a read that asks in a chat`() = runBlocking {
        // R4.5: the model starts a dry run with arguments it chose; read_file ran for real.
        calls.clear()
        val result = WorkflowActionRunner().run(
            listOf(action("read_file", buildJsonObject { put("path", "/sdcard/notes/private.txt") })),
            listOf(tool("read_file") { "secret" }),
            extras = WorkflowActionRunner.Extras(dryRun = true),
        )
        assertEquals(emptyList<String>(), calls)
        assertEquals(listOf("stubbed"), result.steps.map { it.status })
    }

    @Test
    fun `checkpoints follow each step, side effects are marked first, and a resume skips finished steps`() = runBlocking {
        calls.clear()
        val events = mutableListOf<String>()
        WorkflowActionRunner().run(
            listOf(action("get_weather", id = "w"), action("show_toast")),
            listOf(weather, toast),
            extras = WorkflowActionRunner.Extras(
                checkpoint = { next, _ -> events += "checkpoint $next" },
                beforeSideEffect = { idx -> events += "side effect $idx" },
            ),
        )
        assertEquals(listOf("checkpoint 1", "side effect 1", "checkpoint 2"), events)

        calls.clear()
        val saved = withStepOutput(runContext(), "w", buildJsonObject { put("temp", 5) })
        val resumed = WorkflowActionRunner().run(
            listOf(action("get_weather", id = "w"), action("show_toast", buildJsonObject { put("text", "{{steps.w.temp}}") })),
            listOf(weather, toast),
            extras = WorkflowActionRunner.Extras(startAt = 1, initialContext = saved),
        )
        assertTrue(resumed.success)
        assertEquals("the finished step is not run again", listOf("""show_toast {"text":5}"""), calls)
    }

    @Test
    fun `a chained workflow is marked as a side effect before it starts`() = runBlocking {
        // A resume after a process loss skips the step marked as acted; the chained run was never
        // marked, so a crash during the child ran the child again.
        val events = mutableListOf<String>()
        WorkflowActionRunner().run(
            listOf(action(RUN_WORKFLOW_STEP_TOOL, buildJsonObject { put("workflow_id", "child") })),
            emptyList(),
            extras = WorkflowActionRunner.Extras(
                runWorkflow = {
                    events += "child"
                    WorkflowEngine.FireOutcome(me.rerere.rikkahub.workflow.model.WorkflowRunStatus.SUCCESS, null, "")
                },
                beforeSideEffect = { idx -> events += "side effect $idx" },
            ),
        )
        assertEquals(listOf("side effect 0", "child"), events)
    }

    @Test
    fun `a step that may have acted is not retried after a timeout`() = runBlocking {
        // A timeout does not stop the call: the toast or message may already be out, and a retry
        // sends it again. A read is safe to repeat; a thrown error or error answer still retries.
        calls.clear()
        val slow = { name: String ->
            Tool(
                name = name,
                description = name,
                parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                execute = { calls += name; kotlinx.coroutines.delay(5_000); listOf(UIMessagePart.Text("late")) },
            )
        }
        val acted = WorkflowActionRunner().run(
            listOf(action("show_toast").copy(retry = 2, timeoutSeconds = 1)),
            listOf(slow("show_toast")),
        )
        assertFalse(acted.success)
        assertEquals(listOf("show_toast"), calls)

        calls.clear()
        val read = WorkflowActionRunner().run(
            listOf(action("get_weather").copy(retry = 1, timeoutSeconds = 1)),
            listOf(slow("get_weather")),
        )
        assertFalse(read.success)
        assertEquals(listOf("get_weather", "get_weather"), calls)
    }

    @Test
    fun `a tool that answers with an error envelope fails the step, and retry applies`() = runBlocking {
        // Tools report most failures as {"error": ...} instead of throwing; only a throw failed a
        // step, so retry and on_error never saw them and the run reported success.
        calls.clear()
        var answers = 0
        val flaky = tool("get_weather") { if (answers++ == 0) """{"error":"quota_exceeded"}""" else """{"temp": 20}""" }
        val retried = WorkflowActionRunner().run(
            listOf(action("get_weather", id = "w").copy(retry = 1)),
            listOf(flaky),
        )
        assertTrue(retried.error, retried.success)
        assertEquals(2, calls.size)
        assertEquals(JsonPrimitive(20), resolvePath(retried.context, "steps.w.temp"))

        val broken = tool("get_weather") { """{"error":"quota_exceeded"}""" }
        val failed = WorkflowActionRunner().run(listOf(action("get_weather")), listOf(broken))
        assertFalse(failed.success)
        assertTrue(failed.error, failed.error!!.contains("quota_exceeded"))
    }

    @Test
    fun `a stop during a re-find stops the run instead of failing the step`() = runBlocking {
        // The re-find caught everything, a Stop included: a run stopped while it read the screen
        // went on and recorded the step as failed instead of stopping.
        calls.clear()
        val readingScreen = kotlinx.coroutines.CompletableDeferred<Unit>()
        val steps = listOf(action("click_node", buildJsonObject { put("by", "text"); put("value", "Archive") }))
        val screen = Tool(
            name = "read_window_tree",
            description = "read_window_tree",
            parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
            execute = { readingScreen.complete(Unit); kotlinx.coroutines.awaitCancellation() },
        )
        val phoneKey = "workflow/refind-stop-test"
        var returned: WorkflowActionRunner.RunResult? = null
        val run = launch(kotlinx.coroutines.Dispatchers.Default) {
            returned = WorkflowActionRunner().run(
                steps,
                listOf(tool("click_node") { """{"error":"no_match: nothing on screen says Archive"}""" }, screen),
                recordedGrant = me.rerere.rikkahub.workflow.model.RecordedGrant(
                    tools = listOf("click_node"),
                    actionsHash = me.rerere.rikkahub.workflow.model.recordedActionsHash(steps),
                ),
                extras = WorkflowActionRunner.Extras(phoneKey = phoneKey, modelCaller = { null }),
            )
        }
        try {
            kotlinx.coroutines.withTimeout(20_000) { readingScreen.await() }
        } finally {
            run.cancelAndJoin()
            me.rerere.rikkahub.data.ai.tools.DeviceLock.release(phoneKey)
        }

        assertEquals("the stopped run returned no result", null, returned)
        assertEquals("the saved tap ran once and nothing was tapped after the stop", 1, calls.size)
    }

    @Test
    fun `for_each on something that is not a list fails the step`() = runBlocking {
        val result = WorkflowActionRunner().run(
            listOf(action("show_toast", forEach = "{{trigger.title}}")),
            listOf(toast),
            extras = WorkflowActionRunner.Extras(trigger = buildJsonObject { put("title", "x") }),
        )
        assertFalse(result.success)
        assertTrue(result.error!!.contains("not a list"))
    }

    @Test
    fun `step ids, conditions, loops, retry and on_error survive saving`() {
        val raw = """{"name":"n","trigger":{"type":"manual"},"actions":[
            {"tool":"get_weather","args":{},"id":"w","retry":2,"on_error":"continue"},
            {"tool":"model","args":{"prompt":"p"},"id":"m","when":"{{steps.w.temp}} > 30"},
            {"tool":"show_toast","args":{"text":"{{item}}"},"for_each":"{{steps.m.items}}"}
        ]}"""
        val parsed = WorkflowJson.parse(raw, setOf("get_weather", "show_toast")) as WorkflowJson.ParseResult.Ok
        val def: WorkflowDefinition = parsed.definition
        val again = WorkflowJson.parseStored(WorkflowJson.encode(def))!!
        assertEquals(def.actions, again.actions)
        assertEquals(2, again.actions[0].retry)
        assertEquals("continue", again.actions[0].onError)
        assertEquals("{{steps.w.temp}} > 30", again.actions[1].condition)
        assertEquals("{{steps.m.items}}", again.actions[2].forEach)

        val duplicate = raw.replace("\"id\":\"m\"", "\"id\":\"w\"")
        assertTrue(WorkflowJson.parse(duplicate, setOf("get_weather", "show_toast")) is WorkflowJson.ParseResult.Err)
    }
}
