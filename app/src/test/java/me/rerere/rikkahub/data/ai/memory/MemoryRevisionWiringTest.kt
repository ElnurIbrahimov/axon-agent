package me.rerere.rikkahub.data.ai.memory

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory SOTA program - pins the revision-trail wiring end to end so a refactor cannot
 * silently drop the trail from recall, the write path, or the extraction pipeline.
 */
class MemoryRevisionWiringTest {

    @Test
    fun `recall threads supersessions into the prompt`() {
        val adapter = File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        assertTrue(adapter.contains("recentSupersessions("))
        assertTrue(adapter.contains("MemoryRepository.RECENT_SUPERSESSION_WINDOW_MS"))
        assertTrue(adapter.contains("previous = previous"))
        val prompts = File("src/main/java/me/rerere/rikkahub/data/ai/GenerationPrompts.kt").readText().replace("\r\n", "\n")
        assertTrue(prompts.contains("MEMORY_MAX_PREVIOUS_ENTRIES"))
        assertTrue(prompts.contains("put(\"previous\","))
    }

    @Test
    fun `write path preserves replaced text`() {
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("updateContentWithRevision("))
        assertTrue(repo.contains("deleteMemoryWithRevision("))
        assertTrue(repo.contains("fun restoreRevision("))
        assertTrue(repo.contains("reason = \"merge\""))
        // applyMemoryOps (MemoryOpsApplier) hands updates to reconsolidateUpdate, which writes them.
        val ops = File("src/main/java/me/rerere/rikkahub/data/ai/memory/belief/Reconsolidation.kt").readText().replace("\r\n", "\n")
        assertTrue("extraction passes the model-declared reason", ops.contains("reason = op.reason,"))
    }

    @Test
    fun `detail sheet surfaces the revision trail`() {
        val sheet = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/MemoryDetailSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("memoryRepository.revisionsFor("))
        assertTrue(sheet.contains("restoreRevision("))
        assertTrue(sheet.contains("memory_history_title"))
        assertTrue(sheet.contains("memoryRevisionReasonLabel"))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("MemoryDetailSheet("))
        assertTrue(page.contains("onOpenDetail"))
    }

    @Test
    fun `conflict review is wired end to end`() {
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("findSuspectedConflicts"))
        val vm = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun checkConflicts("))
        assertTrue(vm.contains("fun resolveConflict("))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("memory_conflicts_title"))
        assertTrue(page.contains("onResolveConflict"))
    }

    @Test
    fun `journal-page memories start as inferred, not as his own words`() {
        val worker = File("src/main/java/me/rerere/rikkahub/service/MemoryDreamWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("reconcileExtracted(pool, item.text, provenance = Provenance(BeliefSource.INFERRED))"))
    }

    @Test
    fun `labile rows are filtered by relation, and revisions of memories gone from the bin are pruned nightly`() {
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        val offers = aux.substringAfter("private suspend fun extractionOffers(").substringBefore("private suspend fun <T> forcedOfferLookup(")
        assertTrue(offers, offers.contains("relatedLabileRows(rows, probe, cosine, floor)"))
        val service = File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        val upkeep = service.substringAfter("suspend fun runDailyMemoryUpkeep()").substringBefore("private fun postMemoryDigest(")
        assertTrue(upkeep, upkeep.indexOf("memoryRepository.pruneTrash(now)") in 0 until upkeep.indexOf("memoryRepository.pruneRevisionOrphans()"))
    }

    @Test
    fun `both post-turn extractions apply nothing once the message they read is gone`() {
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        val check = "extractionTurnStillCurrent(conversation.currentMessages, service.getConversationFlow(conversationId).value.currentMessages)"
        for (path in listOf("fun extractMemoriesAfterTurn(", "fun extractMerged(")) {
            val body = aux.substringAfter(path).substringBefore("\n    }\n")
            assertTrue(path, body.contains(check))
            assertTrue(path, body.indexOf(check) < body.indexOf("applyAndNote("))
        }
    }

    @Test
    fun `commitments-only extraction adds nothing once the message it read is gone`() {
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        val check = "extractionTurnStillCurrent(conversation.currentMessages, service.getConversationFlow(conversationId).value.currentMessages)"
        val body = aux.substringAfter("fun extractCommitmentsAfterTurn(").substringBefore("\n    }\n")
        assertTrue(body, body.contains(check))
        assertTrue(body, body.indexOf(check) in 0 until body.indexOf("addDrafts("))
    }

    @Test
    fun `the night's score step prunes scored forecasts older than 180 days`() {
        val worker = File("src/main/java/me/rerere/rikkahub/service/MemoryDreamWorker.kt").readText().replace("\r\n", "\n")
        val score = worker.substringAfter("score = {").substringBefore("forecast = {")
        assertTrue(score, score.contains("forecastDao.pruneBefore(cutoff)"))
        assertTrue(score, score.contains("ForecastScorer.KEEP_SCORED_MS"))
        assertTrue(me.rerere.rikkahub.data.ai.memory.surprise.ForecastScorer.KEEP_SCORED_MS == 180L * 24 * 60 * 60 * 1000)
    }

    @Test
    fun `compaction distillation is wired`() {
        val service = File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        // I8.2 - the distillation body moved; the aux-kind dispatch stays in the service.
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("fun distillMemoriesFromCompaction("))
        assertTrue(service.contains("AuxJobKind.COMPACTION_DISTILL"))
        assertTrue(aux.contains("buildSummaryDistillationPrompt("))
        assertTrue(aux.contains("data.ai.memory.applyMemoryOps("))
        val extractor = File("src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryExtractor.kt").readText().replace("\r\n", "\n")
        assertTrue(extractor.contains("fun buildSummaryDistillationPrompt("))
    }

    @Test
    fun `tool-result capture is opt-in and wired`() {
        val extractor = File("src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryExtractor.kt").readText().replace("\r\n", "\n")
        assertTrue(extractor.contains("MEMORY_TOOL_RESULT_SOURCES"))
        assertTrue(extractor.contains("fun userDataToolResults("))
        // I8.2 - extraction moved to ChatAuxJobController.
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("includeToolResults = settings.memoryExtractionFromToolsEnabled"))
        val prefs = File("src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(prefs.contains("memory_extraction_from_tools"))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("onSetMemoryExtractionFromToolsEnabled"))
    }

    @Test
    fun `entity and tag layer is wired`() {
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("fun attachEntities("))
        assertTrue(repo.contains("fun setTags("))
        assertTrue(repo.contains("fun mergeTags("))
        val dao = File("src/main/java/me/rerere/rikkahub/data/db/dao/MemoryDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("memory_entities"))
        assertTrue(dao.contains("memory_entity_link"))
        val ops = File("src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryOpsApplier.kt").readText().replace("\r\n", "\n")
        assertTrue(ops.contains("repo.attachEntities("))
        val extractor = File("src/main/java/me/rerere/rikkahub/data/ai/memory/MemoryExtractor.kt").readText().replace("\r\n", "\n")
        assertTrue(extractor.contains("stringListOf(obj, \"entities\""))
        val sheet = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/MemoryDetailSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("entitiesForMemory("))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("activeTag"))
    }

    @Test
    fun `trust UX is wired`() {
        val sheet = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/MemoryDetailSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("getConversationById("))
        assertTrue(sheet.contains("Screen.Chat(id = raw)"))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SnackbarResult.ActionPerformed"))
        assertTrue(page.contains("onUndoDelete(memory)"))
        assertTrue(page.contains("memoryChangeDigest(memories"))
        val vm = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun undoDeleteMemory("))
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("fun restoreDeleted("))
    }

    @Test
    fun `review queue is wired`() {
        val vm = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("val reviewCandidates"))
        assertTrue(vm.contains("fun markMemoryReviewed("))
        val page = File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("memory_review_title"))
        assertTrue(page.contains("MemoryReviewRow("))
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("fun markReviewed("))
    }

    // 2026-10-22 ten-lens L04-9 - the model-facing tool was the one write path that skipped the
    // paraphrase merge, so a re-worded fact stacked a duplicate next to the original.
    @Test
    fun `the model-facing create path merges paraphrases like every other write`() {
        val adapter = File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        assertTrue(adapter.contains("memoryRepo.reconcileExtracted("))
        val createBlock = adapter.substringAfter("onCreation = {").substringBefore("onUpdate = {")
        assertFalse("the tool must not bypass the merge", createBlock.contains("memoryRepo.addMemory("))
    }
}
