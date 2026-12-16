package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import androidx.work.WorkManager
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app's real LocalTools, built from its own Koin graph (the chat-engine rig), and the tools it
 * hands a turn: which are offered, and that each acts for the assistant and the run that called it.
 * These replace source pins that read LocalTools.kt and McpControlTools.kt for the call text (B9c,
 * P1t): a renamed argument kept those green while the tool did something else.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalToolsWiringTest {

    private var rig: ChatEngineRig? = null

    @After
    fun close() {
        // download_file hands its work to WorkManager: none of it outlives the test.
        rig?.let { WorkManager.getInstance(it.app).cancelAllWork() }
        rig?.close()
    }

    /** The calling assistant (A) is not the one the app's pointer is on (B). */
    private val caller = Assistant(id = Uuid.random(), name = "Caller", enabledSkills = setOf("weather-js"))
    private val current = Assistant(id = Uuid.random(), name = "Current", enabledSkills = setOf("notes-js"))

    /** A turn he is present for: an in-app chat of the calling assistant. */
    private val inChat = ToolInvocationContext(callerAssistantId = caller.id.toString(), callerConversationId = Uuid.random().toString())

    /** A run with no one to ask: headless, not his own channel. */
    private val unattended = inChat.copy(isHeadless = true)

    private fun rigWith(configure: (Settings) -> Settings = { it }): ChatEngineRig =
        ChatEngineRig(configure = { configure(it.copy(assistants = listOf(caller, current), assistantId = current.id)) }).also { rig = it }

    private fun ChatEngineRig.tools(options: List<LocalToolOption>, context: ToolInvocationContext = inChat): List<Tool> =
        koin.get<LocalTools>().getTools(options, context)

    private fun ChatEngineRig.run(tool: Tool, args: JsonElement): JsonObject {
        val parts = drive { tool.execute(args) }
        val text = parts.filterIsInstance<UIMessagePart.Text>().last().text
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.error(): String? = this["error"]?.jsonPrimitive?.contentOrNull

    private fun List<Tool>.named(name: String): Tool = single { it.name == name }

    // Registration

    @Test
    fun `every assistant is offered the job records, with no switch on`() {
        val names = rigWith().tools(emptyList()).map { it.name }
        assertTrue(names.containsAll(listOf("exec_jobs_list", "exec_job_read", "exec_job_stop")))
    }

    @Test
    fun `scheduled jobs come with edit_job`() {
        val rig = rigWith()
        assertTrue(rig.tools(listOf(LocalToolOption.CronJobs)).any { it.name == "edit_job" })
        assertFalse(rig.tools(emptyList()).any { it.name == "edit_job" })
    }

    @Test
    fun `media generation is one stored switch that brings the image, video and music tools`() {
        assertEquals(LocalToolOption.MediaGeneration, Json.decodeFromString(LocalToolOption.serializer(), """{"type":"media_generation"}"""))
        val names = rigWith().tools(listOf(LocalToolOption.MediaGeneration)).map { it.name }
        assertTrue(names.containsAll(listOf("generate_image", "edit_image", "generate_video", "video_generation_status", "generate_music")))
    }

    // MCP control: the calling assistant

    @Test
    fun `mcp_list reads servers as enabled for the calling assistant, not the app's current one`() {
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(enable = false, name = "Docs"),
            url = "https://mcp.example.com/mcp",
        )
        val rig = rigWith {
            it.copy(
                mcpServers = listOf(server),
                assistants = listOf(caller.copy(mcpServers = setOf(server.id)), current),
            )
        }
        val listed = rig.run(rig.tools(listOf(LocalToolOption.McpControl)).named("mcp_list"), JsonObject(emptyMap()))
        val row = listed.getValue("servers").jsonArray.single().jsonObject
        assertTrue(row.getValue("enabled_for_assistant").jsonPrimitive.boolean)
    }

    @Test
    fun `mcp_add enables the new server for the calling assistant only`() {
        val rig = rigWith()
        val added = rig.run(
            rig.tools(listOf(LocalToolOption.McpControl)).named("mcp_add"),
            buildJsonObject {
                put("transport", "streamable_http")
                put("name", "Docs")
                put("url", "https://mcp.example.com/mcp")
                put("enabled", false)
            },
        )
        assertEquals(null, added.error())
        val settings = rig.settings.settingsFlow.value
        val id = settings.mcpServers.single { it.commonOptions.name == "Docs" }.id
        assertTrue(id in settings.assistants.single { it.id == caller.id }.mcpServers)
        assertFalse(id in settings.assistants.single { it.id == current.id }.mcpServers)
    }

    @Test
    fun `mcp_add refuses a loopback server in a run with no one to ask, and adds it in a chat`() {
        val rig = rigWith()
        val loopback = buildJsonObject {
            put("transport", "streamable_http")
            put("name", "Local")
            put("url", "http://127.0.0.1:8808/mcp")
            put("enabled", false)
        }
        // No conversation: nobody can approve, so the tool gets unattendedCaller = true.
        val noConversation = ToolInvocationContext(callerAssistantId = caller.id.toString())
        val refused = rig.run(rig.tools(listOf(LocalToolOption.McpControl), noConversation).named("mcp_add"), loopback)
        assertEquals("loopback_in_headless_context", refused.error())
        assertEquals(null, rig.run(rig.tools(listOf(LocalToolOption.McpControl), inChat).named("mcp_add"), loopback).error())
    }

    @Test
    fun `mcp_update keeps the stored headers and sign-in when no headers are passed`() {
        val oauth = McpOAuthState(enabled = true, clientId = "client-1", accessToken = "token-1")
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(enable = false, name = "Docs", headers = listOf("X-Team" to "blue"), oauth = oauth),
            url = "https://mcp.example.com/mcp",
        )
        val rig = rigWith { it.copy(mcpServers = listOf(server)) }
        val updated = rig.run(
            rig.tools(listOf(LocalToolOption.McpControl)).named("mcp_update"),
            buildJsonObject {
                put("id", server.id.toString())
                put("transport", "streamable_http")
                put("name", "DocsTwo")
                put("url", "https://mcp.example.com/mcp")
                put("enabled", false)
            },
        )
        assertEquals(null, updated.error())
        val stored = rig.settings.settingsFlow.value.mcpServers.single { it.id == server.id }
        assertEquals("DocsTwo", stored.commonOptions.name)
        assertEquals(listOf("X-Team" to "blue"), stored.commonOptions.headers)
        assertEquals(oauth, stored.commonOptions.oauth)
    }

    @Test
    fun `mcp_list_tools marks a tool whose name cannot be called as not dispatchable`() {
        val server = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(
                enable = false,
                name = "Docs",
                tools = listOf(McpTool(name = "search_docs"), McpTool(name = "has space")),
            ),
            url = "https://mcp.example.com/mcp",
        )
        val rig = rigWith { it.copy(mcpServers = listOf(server)) }
        val listed = rig.run(
            rig.tools(listOf(LocalToolOption.McpControl)).named("mcp_list_tools"),
            buildJsonObject { put("id", server.id.toString()) },
        )
        val rows = listed.getValue("tools").jsonArray.map { it.jsonObject }.associateBy { it.getValue("tool_name").jsonPrimitive.content }
        assertTrue(rows.getValue("search_docs").getValue("dispatchable").jsonPrimitive.boolean)
        assertFalse(rows.getValue("has space").getValue("dispatchable").jsonPrimitive.boolean)
        assertFalse("no name to call it by", rows.getValue("has space").containsKey("dispatchable_name"))
    }

    // run_js: the calling assistant's skills

    @Test
    fun `run_js runs only a skill the calling assistant enabled, whatever the current assistant has`() {
        val rig = rigWith()
        val runJs = rig.tools(listOf(LocalToolOption.JsSkills)).named("run_js")
        assertEquals("skill_not_enabled", rig.run(runJs, buildJsonObject { put("skill_name", "notes-js") }).error())
        // Past the gate: nothing is installed here, so the call stops at the script check.
        assertEquals("script_not_found", rig.run(runJs, buildJsonObject { put("skill_name", "weather-js") }).error())
    }

    // Web tools: writes and his servers only in a run he is present for

    @Test
    fun `web_fetch writes and reaches his servers only in a run he is present for`() {
        val rig = rigWith { it.copy(networkSetting = NetworkSetting(myServers = listOf("192.168.7.20"))) }
        // An extract mode that does not exist ends the call after the address and method checks,
        // before anything is sent.
        val toMyServer = buildJsonObject {
            put("url", "http://192.168.7.20/status")
            put("method", "POST")
            put("extract_mode", "none-such")
        }
        val inChatFetch = rig.tools(emptyList(), inChat).named("web_fetch")
        assertEquals("bad_extract_mode", rig.run(inChatFetch, toMyServer).error())
        val unattendedFetch = rig.tools(emptyList(), unattended).named("web_fetch")
        assertEquals("blocked_address", rig.run(unattendedFetch, toMyServer).error())
        val toPublic = buildJsonObject {
            put("url", "http://203.0.113.9/form")
            put("method", "POST")
        }
        assertEquals("write_blocked_unattended", rig.run(unattendedFetch, toPublic).error())
    }

    @Test
    fun `download_file reaches his servers only in a run he is present for`() {
        val rig = rigWith { it.copy(networkSetting = NetworkSetting(myServers = listOf("192.168.7.20"))) }
        val file = buildJsonObject { put("url", "http://192.168.7.20/backup.zip") }
        val started = rig.run(rig.tools(listOf(LocalToolOption.Download), inChat).named("download_file"), file)
        assertNotEquals("blocked_address", started.error())
        assertEquals("download started", started["status"]?.jsonPrimitive?.contentOrNull)
        val refused = rig.run(rig.tools(listOf(LocalToolOption.Download), unattended).named("download_file"), file)
        assertEquals("blocked_address", refused.error())
    }
}
