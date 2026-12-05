package me.rerere.rikkahub.workflow

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A workflow replay that taps and types on the phone shows the agent pill (with its Pause and
 * Stop) like a chat turn does, and the Quick Settings Stop tile ends it. The pill is an overlay
 * window and the tile a TileService, neither of which runs in :app's JVM tests, so the call
 * sites are pinned; the tile's busy rule is behaviour-tested in StopAgentTileStateTest.
 */
class WorkflowPillWiringTest {

    private val engine = SourcePin.text("app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt")
    private val tile = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/StopAgentTileService.kt")

    @Test
    fun `a screen-driving run brings the pill up, feeds it and takes it down`() {
        assertTrue(SourcePin.contains(engine, "def.actions.any { bringsUpAgentPill(it.tool) }"))
        assertTrue(SourcePin.contains(engine, "AgentOverlay.show(appContext)"))
        assertTrue(SourcePin.contains(engine, "AgentOverlay.update(agentOverlayStatus(name, update.tool, update.index, update.total))"))
        val finallyBlock = SourcePin.stripComments(engine).substringAfter("val budgeted = try {")
            .substringAfter("} finally {").substringBefore("abortRequested.remove(workflowId)")
        assertTrue("the pill goes in the run's finally", finallyBlock.contains("AgentOverlay.hide(appContext)"))
    }

    @Test
    fun `the stop tile resumes a pause and aborts running workflows`() {
        assertTrue(SourcePin.contains(tile, "AgentPause.resume()"))
        assertTrue(SourcePin.contains(tile, "forEach(workflowEngine::requestAbort)"))
        assertTrue(SourcePin.contains(tile, "stopTileBusy("))
    }
}
