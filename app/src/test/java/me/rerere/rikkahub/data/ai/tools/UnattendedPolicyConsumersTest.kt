package me.rerere.rikkahub.data.ai.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the unattended policy across its consumers (plan phase 2.4). Every path that executes
 * tools with no live approval channel must route through [ToolApprovalDefaults.allowedUnattended];
 * a future consumer that re-derives its own list must fail this test instead of silently
 * widening the unattended surface (which is how the previous 10-name-only block happened).
 */
class UnattendedPolicyConsumersTest {

    private fun read(path: String): String {
        val f = File(path)
        assertTrue("missing source file: $path", f.exists())
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `headless predicate routes through allowedUnattended`() {
        val src = read("src/main/java/me/rerere/rikkahub/service/chat/ChatToolAutoApproval.kt")
        assertTrue(
            "the headless per-call-consent block must use ToolApprovalDefaults.allowedUnattended",
            src.contains("allowedUnattended(toolName)"),
        )
        assertTrue(
            "the headless block must keep the shouldAutoApprove gate",
            src.contains("shouldAutoApprove(conversationId)"),
        )
    }

    @Test
    fun `workflow fire path routes through allowedUnattended`() {
        val src = read("src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt")
        assertTrue(
            "the workflow action runner must refuse via the shared workflow predicate",
            // Match the call, not one specific line-wrapping of the qualified name.
            src.contains("allowedInWorkflowAction(action.tool"),
        )
    }

    @Test
    fun `direct-mode runner routes through allowedInDirectJob which delegates to allowedUnattended`() {
        // deep-10 follow-up: the runner uses allowedInDirectJob() - the same policy with a
        // single, documented exemption (post_notification, because the runner executes a
        // literal user-authored action list). The delegation keeps the shared-policy intent.
        val src = read("src/main/java/me/rerere/rikkahub/service/DirectModeActionRunner.kt")
        assertTrue(
            "the direct-mode runner must refuse via ToolApprovalDefaults.allowedInDirectJob",
            src.contains("allowedInDirectJob(action.tool)"),
        )
        val policy = read("src/main/java/me/rerere/rikkahub/data/ai/tools/ToolApprovalDefaults.kt")
        assertTrue(
            "allowedInDirectJob must delegate to allowedUnattended",
            policy.contains("allowedUnattended(toolName) || toolName == \"post_notification\""),
        )
    }

    @Test
    fun `unattended consumers do not gate on the interactive always-allow answer`() {
        // allowsAlwaysAllow answers the INTERACTIVE "Always Allow" question; unattended
        // consumers must not use it as their gate. Interactive surfaces (Telegram keyboards,
        // the in-app approval dialog) legitimately still do.
        val headless = read("src/main/java/me/rerere/rikkahub/service/chat/ChatToolAutoApproval.kt")
        assertTrue(
            "ChatService headless block must not gate on allowsAlwaysAllow",
            !headless.contains("allowsAlwaysAllow(toolName)"),
        )
        val workflow = read("src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt")
        assertTrue(
            "WorkflowEngine must not gate on allowsAlwaysAllow",
            !workflow.contains("allowsAlwaysAllow(action.tool)"),
        )
        val direct = read("src/main/java/me/rerere/rikkahub/service/DirectModeActionRunner.kt")
        assertTrue(
            "DirectModeActionRunner must not gate on allowsAlwaysAllow",
            !direct.contains("allowsAlwaysAllow"),
        )
    }

    @Test
    fun `generation loop consults the headless per-call-consent block`() {
        // deep-10 03 - the loop-side enforcement point: the predicate injected by ChatService
        // must be invoked before a tool executes.
        // audit-2026-10-23 1.8 - and with the tool's ARGUMENTS: a parked cron approval is bound
        // to the arguments the user saw, so the gate cannot decide on the name alone.
        val src = read("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(
            "the loop must invoke the injected headless consent predicate with the tool's input",
            src.contains("isHeadlessPerCallConsentBlock(tool.toolName, tool.input)"),
        )
    }

    @Test
    fun `web_fetch writes and his servers follow the one interactive definition`() {
        // M2/M5: a write method and the My servers list need him present (an in-app chat or his
        // Telegram chat), by the same isInteractiveCaller; a chat grant never covers a write.
        val tools = read("src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt")
        assertTrue(tools.contains("allowWrite = me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(invocationContext)"))
        assertTrue(tools.contains("egress = me.rerere.rikkahub.data.ai.net.egressPolicyFor("))
        // Fix round 1, P-ex1: download_file follows the same policy (DownloadToolTest).
        assertTrue(tools.contains("downloadTool(\n                    context,\n                    egress = me.rerere.rikkahub.data.ai.net.egressPolicyFor("))
        val loop = read("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(loop.contains("ToolApprovalDefaults.grantPaused("))
        assertTrue(loop.contains("isToolAutoApproved(tool.toolName, grantPaused, tripwire)"))
        // M7 (+ fix round 1, m7): YOLO's tripwire knows his servers, the page the browser is on and
        // his MCP servers on his network (YoloTripwireTest).
        assertTrue(loop.contains("MyServers.entries(settings.networkSetting.myServers)"))
        assertTrue(loop.contains("privateMcpToolPrefixes(settings.mcpServers, myServers)"))
        assertTrue(loop.contains("BrowserController.pageHost()"))
        assertTrue(loop.contains("tool.toolName, tool.input, review, untrusted, seen, myServers, pageOnMyServer, privateMcp,"))
        // Both browsers note the page they show (WebView.getUrl() is main-thread only).
        val headless = read("src/main/java/me/rerere/rikkahub/browser/HeadlessBrowserSession.kt")
        assertTrue(headless.contains("if (profileName == null) BrowserController.notePageStarted(url)"))
        val foreground = read("src/main/java/me/rerere/rikkahub/browser/BrowserView.kt")
        assertTrue(foreground.contains("BrowserController.notePageStarted(url)"))
    }

    @Test
    fun `a sealed run's model has no built-in provider tools`() {
        // PinnedRunPolicyTest.sealedRunStripsBuiltInProviderTools: provider search / URL context
        // run server-side, outside every app gate, so the turn's model goes through modelForRun.
        val chat = read("src/main/java/me/rerere/rikkahub/service/ChatService.kt")
        assertTrue(chat.contains("val model = modelForRun("))
        assertTrue(chat.contains("sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId)"))
        // PinnedRunPolicyTest.sealedRunCompactionStripsBuiltInTools: so does a compaction summary.
        val compaction = read("src/main/java/me/rerere/rikkahub/service/chat/ChatCompactionController.kt")
        assertTrue(compaction.contains("val model = compactionModelFor(settings, conversation.id)"))
        assertTrue(!compaction.contains("val model = resolveCompressionModel(settings)"))
        // PinnedRunPolicyTest.sealedRunTitleStripsBuiltInTools: and the title call. It runs after
        // the worker unseals, so the turn captures the seal when it schedules the call.
        assertTrue(chat.contains("val titleSealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId)"))
        assertTrue(chat.contains("aux.generateTitle(conversationId, finalConversation, sealed = titleSealed)"))
        val aux = read("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt")
        assertTrue(aux.contains("val model = titleModelFor(settings, sealed)"))
        // PinnedRunPolicyTest.sealedRunSkipsMemoryRelevanceCheck: the one pre-turn helper call is
        // skipped in a sealed run.
        val gate = chat.substringAfter("if (runsMemoryRelevanceCheck(", "").substringBefore("checkMemoryRelevance(")
        assertTrue("the gate asks whether the run is sealed", gate.contains("sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),"))
    }

    @Test
    fun noToolReferencesPinnedGrantRepository() {
        // Only he makes pins, on the scheduled-job screens after a biometric prompt: no code the
        // model can reach (tools live in data/ai/tools, room/, browser/, skills/, subagent/, mcp/
        // and more) may touch the pin store. The whole main source set is scanned.
        val allowed = setOf(
            "data/pins/PinMac.kt",
            "data/pins/PinnedGrantRepository.kt",
            "data/db/dao/PinnedGrantDao.kt",
            "data/db/AppDatabase.kt",
            "data/repository/ScheduledJobRepository.kt",
            "di/AppModule.kt",
            "di/DataSourceModule.kt",
            "service/CronJobWorker.kt",
            "ui/pages/setting/scheduledjobs/PinnedApprovalsVM.kt",
        )
        val root = File("src/main/java/me/rerere/rikkahub")
        val store = Regex("PinnedGrantRepository|PinnedGrantDao|pinnedGrantDao|PinMac")
        val touching = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && store.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toSet()
        assertTrue("code outside the allowed files reaches the pin store: ${touching - allowed}", (touching - allowed).isEmpty())
        // Whatever the variable is called: a PinnedGrantRepository's create( is called only in the VM.
        val creators = touching.filter { path ->
            val text = File(root, path).readText()
            val names = Regex("""(\w+)\s*:\s*[\w.]*PinnedGrantRepository\b""").findAll(text).map { it.groupValues[1] }.toSet()
            names.any { text.contains("$it.create(") } || text.contains("PinnedGrantRepository>().create(")
        }
        assertEquals("only the scheduled-job screens create pins", listOf("ui/pages/setting/scheduledjobs/PinnedApprovalsVM.kt"), creators)
    }
}
