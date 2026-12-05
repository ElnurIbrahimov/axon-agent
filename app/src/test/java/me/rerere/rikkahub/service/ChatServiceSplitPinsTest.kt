package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * I8 - pins the ChatService decomposition contract while the class is split into
 * owner-referencing controllers (service/chat/ package).
 *
 * Rules pinned here:
 *  1. The public API surface survives: every member other components call stays present
 *     as `fun <name>(` (extractions may make the body a one-line delegate to a controller).
 *  2. A controller is ALWAYS constructed as `by lazy { Controller(this) }` - never eagerly
 *     (construction order) and never via DI (the split is deliberately Koin-free).
 *  3. The controller list grows one entry per extraction commit; the final state requires
 *     all five. (Kept progressive so every commit in the wave is green.)
 *  4. Controllers never call their own same-named member through `service.` - the
 *     delegate -> controller -> delegate loop recurses forever and nothing else catches
 *     it (dig 2026-10-12 report 01 Finding 6).
 *  5. Service forwards are PURE single-call delegates - `= prop.name(args)` and nothing
 *     else on the statement (extraction commits kept bodies in the controllers, not in
 *     the service).
 */
class ChatServiceSplitPinsTest {

    private val servicePath = "src/main/java/me/rerere/rikkahub/service/ChatService.kt"
    private val service = File(servicePath).readText().replace("\r\n", "\n")

    @Test
    fun `memory undo re-attaches the captured entity links`() {
        // deep-10 C33 - delete captures link ids; undo passes them back for re-attachment.
        val vm = File(
            "src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(vm.contains("deletedEntityIds[memory.id] = linkedEntityIds"))
        assertTrue(vm.contains("entityIds = deletedEntityIds.remove(memory.id).orEmpty()"))
        val repo = File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("entityIds: List<Long> = emptyList()"))
        assertTrue(repo.contains("undo link re-attach failed"))
    }

    @Test
    fun `backup merge import carries favorites and compaction rows`() {
        // deep-10 C32.
        val browser = File("src/main/java/me/rerere/rikkahub/data/sync/BackupBrowser.kt").readText().replace("\r\n", "\n")
        // 2026-10-22 ten-lens L05-8 - the merge entry point widened: sides = favorites +
        // compaction + artifacts + the conversation's files.
        assertTrue(browser.contains("copyConversationSides(staged, archive, id, nodes)"))
        assertTrue(browser.contains("copyFavoritesAndCompaction(staged, conversationId)"))
        assertTrue(browser.contains("getFavoriteNodeIdsOfConversation(conversationId)"))
        assertTrue(browser.contains("conversationCompactionDao().upsert(row)"))
    }

    @Test
    fun `live updates use a stable tag and fixed id`() {
        // deep-10 C08 - a process kill must not strand an un-cancellable ongoing notification.
        val controller = File(
            "src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(controller.contains("LIVE_UPDATE_NOTIFICATION_ID"))
        assertTrue(controller.contains("tag = liveUpdateTag(conversationId)"))
        assertFalse(controller.contains("fun getLiveUpdateNotificationId"))
    }

    @Test
    fun `title and pin writes are field-targeted, not whole-row snapshots`() {
        // deep-10 C07.
        val routes = File("src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt").readText().replace("\r\n", "\n")
        assertFalse(routes.contains("saveConversation(uuid, conversation.copy(title = title))"))
        assertFalse(routes.contains("saveConversation(uuid, conversation.copy(isPinned"))
        assertTrue(routes.contains("chatService.renameConversation(uuid, title)"))
        assertTrue(routes.contains("chatService.setConversationPinned(uuid"))
        val aux = File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("service.renameConversation(conversationId, title)"))
        val mut = File("src/main/java/me/rerere/rikkahub/service/chat/ChatConversationMutationController.kt").readText().replace("\r\n", "\n")
        assertTrue(mut.contains("suspend fun setConversationPinned("))
        assertTrue(mut.contains("service.conversationRepo.updatePinStatus(conversationId, pinned)"))
    }

    @Test
    fun `approval resume kick is gated on an applied decision`() {
        // deep-10 C06 - a duplicate tap must not kick a second resume.
        val controller = File(
            "src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(controller.contains("var decisionApplied = false"))
        assertTrue(controller.contains("decisionApplied = true"))
        assertTrue(controller.contains("if (decisionApplied && !pendingNow) {"))
        assertFalse(controller.contains("if (!pendingNow) {"))
        // exactly one emit, riding the decisionApplied gate (indent-run substring checks are
        // unreliable - a longer space run contains a shorter one).
        assertEquals(
            1,
            Regex(Regex.escape("service._generationDoneFlow.emit(conversationId)")).findAll(controller).count(),
        )
        assertTrue(controller.contains("if (decisionApplied) {"))
    }

    @Test
    fun `session teardown evicts the notification id sequence`() {
        // deep-10 C03 - both teardown paths must drop the per-conversation sequence.
        val controller = File(
            "src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(controller.contains("fun dropConversationSequence"))
        val evictions = Regex(Regex.escape("notifications.dropConversationSequence("))
            .findAll(service).count()
        assertTrue("removeSession + dropSession must both evict (found $evictions)", evictions >= 2)
    }

    /** Controller property in ChatService -> controller class it constructs. */
    private val controllerProps = mapOf(
        "notifications" to "ChatNotificationController",
        "aux" to "ChatAuxJobController",
        "mutations" to "ChatConversationMutationController",
        "approval" to "ChatApprovalController",
        "compactionController" to "ChatCompactionController",
    )

    /** Members other components call; the split must never drop one. */
    private val publicSurface = listOf(
        "ensureHydrated", "prepareHeadlessConversation", "errorCount", "terminalFailureFor",
        "addError", "dismissError", "clearAllErrors", "cleanup", "dropSession",
        "deleteConversation", "deleteConversationsOfAssistant", "restoreConversation",
        "addConversationReference", "removeConversationReference", "getConversationFlow",
        "getGenerationJobStateFlow", "getProcessingStatusFlow", "getConversationJobs",
        "initializeConversation", "getMessageQueueFlow", "removeQueuedMessage",
        "beginEditQueuedMessage", "finishEditQueuedMessage", "resumeMessageQueue",
        "sendMessage", "enqueueVoiceMessage", "regenerateAtMessage", "handleToolApproval",
        "rerunTool", "repairOrphanedPendingToolsOnBoot", "generateTitle",
        "compressConversation", "compressConversationAsync", "conversationPendingIntent",
        "updateConversationState", "setConversationMemoryEnabled", "moveConversationToFolder",
        "renameConversation", "hasGeneratingConversationInFolder", "deleteFolder",
        "saveIfSessionTracked", "saveConversation",
        "stripDailyBriefPrompt", "stripCronDeliveryDirective", "peekConversationState",
        "translateMessage", "editMessage",
        "forkConversationAtMessage", "askPanel", "selectMessageNode", "deleteMessage",
        "clearTranslationField", "stopGeneration",
    )

    /** Grows one entry per extraction commit; I8.5 leaves all five present. */
    private val extractedControllers: List<String> = listOf(
        "ChatNotificationController",
        "ChatAuxJobController",
        "ChatConversationMutationController",
        "ChatApprovalController",
        "ChatCompactionController",
    )

    private val allControllerNames = listOf(
        "ChatNotificationController",
        "ChatAuxJobController",
        "ChatConversationMutationController",
        "ChatApprovalController",
        "ChatCompactionController",
    )

    @Test
    fun `public API surface intact`() {
        publicSurface.forEach { name ->
            assertTrue(
                "ChatService must still expose fun $name( - the split renamed or dropped it",
                service.contains("fun $name("),
            )
        }
    }

    @Test
    fun `extracted controllers exist and are lazily constructed`() {
        extractedControllers.forEach { name ->
            assertTrue(
                "$name missing in ChatService - extraction commit must wire it",
                service.contains("by lazy { $name(this) }"),
            )
        }
    }

    @Test
    fun `any controller appears only as a lazy construction`() {
        // Applies the moment a controller name first shows up in the file: the construction
        // form is fixed, so no eager construction can slip in during later edits.
        allControllerNames.forEach { name ->
            if (service.contains(name)) {
                assertTrue(
                    "$name must be constructed as `by lazy { $name(this) }` (found the name " +
                        "without that construction form)",
                    service.contains("by lazy { $name(this) }"),
                )
            }
        }
    }

    @Test
    fun `controllers never call their own same-named member through service`() {
        val dir = File("src/main/java/me/rerere/rikkahub/service/chat")
        assertTrue("chat controller dir missing", dir.isDirectory)
        dir.listFiles { f: File -> f.extension == "kt" }!!.sortedBy { it.name }.forEach { f ->
            val text = f.readText().replace("\r\n", "\n")
            val names = Regex("\\bfun\\s+(\\w+)\\s*[<(]").findAll(text).map { it.groupValues[1] }.toSet()
            names.forEach { n ->
                assertTrue(
                    "${f.name} calls service.$n( but also declares fun $n - " +
                        "same-name forwards recurse forever (dig 01 F6)",
                    !Regex("service\\.${Regex.escape(n)}\\s*\\(").containsMatchIn(text),
                )
            }
        }
    }

    @Test
    fun `service forwards are pure single-call delegates`() {
        var forwards = 0
        controllerProps.keys.forEach { prop ->
            Regex("=\\s*${Regex.escape(prop)}\\.(\\w+)\\(").findAll(service).forEach { m ->
                // Delegate form only: the `=` either starts the line (continuation) or has a
                // `)` before it (end of a fun signature). Named arguments (`x = prop.f()`) and
                // property chains are call sites, not delegates.
                val lineStart = service.lastIndexOf('\n', m.range.first) + 1
                val before = service.substring(lineStart, m.range.first)
                val isDelegate = before.isBlank() || before.trimEnd().endsWith(")")
                if (!isDelegate) return@forEach
                forwards++
                val open = m.range.last
                var depth = 0
                var i = open
                while (i < service.length) {
                    when (service[i]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) break
                        }
                    }
                    i++
                }
                assertTrue("unbalanced forward for $prop.${m.groupValues[1]}", depth == 0)
                var j = i + 1
                while (j < service.length && (service[j] == ' ' || service[j] == '\t')) j++
                val next = service.getOrNull(j)
                assertTrue(
                    "delegate must end the statement: ${prop}.${m.groupValues[1]} has trailing code",
                    next == null || next == '\r' || next == '\n',
                )
            }
        }
        // 28 since the reply-suggestion forward (generateSuggestion) was removed.
        assertTrue("expected 28+ controller forwards, found $forwards", forwards >= 28)
    }
}
