# Source-pin ledger

**Audit reference:** 2026-10-18 P2.4.1. **Status:** classification baseline landed; retirement
in progress. Target: **fewer than 60 pin files** (current: **261**, 2026-11-09).

## Policy

A source pin (a test that reads production source and asserts on its text) is only the right
tool for **wiring that cannot run on the JVM**:

| Category | Keep? | Examples |
|---|---|---|
| `build` | **keep** | signing config shape, ABI matrix, flavor/permission manifest, dependency direction |
| `docs` | keep, few | governance/doc-drift contracts that are themselves the deliverable |
| `source` | keep only if no behavior seam exists | "the retry helper is not duplicated in `:app`", "the loop calls the port" |
| `mixed` | split | if the pin protects behavior, convert to a behavior test and drop the text assertion |
| `other-pin` | triage | repo-name matching outside `app`, etc. |
| `behavior` | n/a | real tests that do not read source |

Rules for a new test: write a **behavior test** first; add a source pin only when the seam is
build-time/manifest-time. When touching a file whose pin you can replace, delete the pin in
the same change and lower the baseline.

## Baseline

`docs/references/source-pin-ledger.json` is the machine baseline, produced by
`tools/classify-source-pins.mjs`. Counts may only go **down**; raising one is a reviewed
diff:

```bash
node tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json
```

### Text assertions (2026-12-12)

Counting files alone let the habit grow where nobody looked: between 2026-11-16 and 2026-12-11
the pin files went from 261 to 251 while about 337 text assertions were added inside the files
that stayed. So the ledger also counts each pin file's **text assertions**:
`assertions` per file and `totalAssertions` for all of them.

The rule (also in the script header): every `contains(` or `containsMatchIn(` token in a pin
file that is not preceded by a letter, digit or underscore. That catches `src.contains("...")`,
the negative `assertFalse(src.contains(...))` pins, `contains(Regex(...))` and
`Regex(...).containsMatchIn(src)`. It is a syntactic proxy: it also counts a `contains(` on a
collection or in a comment inside a pin file, and it misses `"x" in src` and a loop over many
literals. It is a budget, not a measurement of intent.

`--check` fails when the total grows **or** when any single file's count grows (a pin file that
is not in the ledger counts as 0), so moving assertions from one file into another fails too.
`--write` regenerates the ledger after a reviewed change; a count may only go down.
`SourcePinBudgetTest` applies the same token rule to its own pin-file scan (its file rule
differs slightly, so its total does too) and has its own assertion ceiling, which may also only
go down. First count (2026-12-12): 2,674 assertions in the ledger's 251 pin files; the test's own
scan counts 2,672 in 253 files (it leaves itself out).

Current classification (2026-10-19, 790 test files):

| Category | Files |
|---|---|
| `behavior` (no source read) | 503 |
| `mixed` (source + build/docs markers) | 203 |
| `source` | 70 |
| `other-pin` | 8 |
| `build` | 2 |
| `docs` | 1 |
| `support` (no `@Test`, helpers) | 3 |
| **pin files total** | **284** |

The classifier is heuristic: `mixed` mostly means "reads main source and also mentions a
build/docs marker", so the retirement queue is the `mixed` + `source` sets. The Kotlin
`SourcePinBudgetTest` keeps an independent ceiling (286 by a slightly broader pattern) as a
second brake; the two counters are intentionally not unified.

## Retirement queue (P2.4.1 work)

1. `mixed` pins whose behavior half already has a behavior test (search for duplicated
   assertions; delete the text half).
2. `source` pins that assert only a comment/KDoc phrase or a single `contains("...")` on a
   constant (replace with a pure assertion on the exposed constant where possible).
3. `other-pin` (8) — classify individually; several are repo-root discovery helpers.

Do **not** delete `build`/`docs` pins: they are the architecture contract the audit told us
to keep (signing, ABI, flavors, permission surface, dependency direction, governance docs).

## Retirement scan (2026-10-19)

First retirement sweep, mechanical and evidence-first. No pin **file** was deleted; one
noise assertion was:

- **Duplicate scan** (files sharing >=3 `contains("...")` literals, Jaccard-ranked): the only
  pair was `CronReplyReceiverTest` and `ChatNotificationActionReceiverTest`. They pin the
  same *shape* (`RemoteInput.getResultsFromIntent`, deleted-conversation guard) on two
  **different** receivers, so deleting either would drop coverage. Kept.
- **Marker-only pins** (assertions whose literals are all comment markers): none.
- **Marker-text assertions inside pins**: one — `RegenDiffTest` asserted the literal comment
  `"SOTA plan 4.3 ..."` in `ChatVM.kt`. Removed; the file's remaining assertions still pin
  the real wiring. `AGENTS.md` already forbids adding markers, so asserting one was noise.
- **`other-pin` (8)**: inspected; they are repo-root discovery helpers in tests that also
  perform behavior checks, not standalone pins.

Revisit condition: the retirement queue needs a **behavior seam** to exist before a text pin
can be replaced. When a pin's target gets a pure function/interface, convert that pin in the
same change and lower `pinFiles` in the baseline. Do not lower the number by deleting guards.

## 2026-11 review (Phase 8)

The 2026-11-06 review found bugs that green source pins had hidden: the pin saw the call it
expected while the behaviour behind it was wrong. Each fix landed with a behaviour test; this is
where the named pins stand afterwards.

| Pin | Status |
|---|---|
| `BackupCipherTest` restore pin | **Converted.** The decrypt-then-restore step and the export encryption are functions (`withDecryptedBackup`, `encryptBackupIfAsked`) run on real files; the file no longer reads source. |
| `McpSyncCapTest` | No longer reads source: the S26c behaviour tests (Phase 1) replaced its pin. |
| `VoicePhaseBRoundTest`, `ArtifactCspTest`, `WebApprovalPhoneGateTest`, `ToolResultProvenanceTest` | Already behaviour-only. |
| `DeleteUndoWiringTest` | **Kept.** The file-loss bug is covered by `FilesManagerChatTrashTest` (trash, restore, purge on real files). The rest are Compose/VM wiring pins (copy toasts, drawer search, jump pill); `ChatVM` needs `ChatService`, which cannot be built on the JVM (26 dependencies plus the bundled SQLite). |
| `CronApprovalParkingTest` | **Kept, partly behaviour.** The re-park bug (B1) has a behaviour test in the same file (`blockedToolFromConversation` on a resumed transcript). The other tests pin wiring across the worker, scheduler, manifest and DAO SQL. |
| `McpReadOnlyPolicyTest` | **Kept, partly behaviour.** The policy (`mcpToolRequiresApproval`, `withApprovalPolicy`) is behaviour-tested; the pin checks the controller calls it, and the controller builds MCP tools inside `ChatService`. |
| `BootRestoreGateCoverageTest` | **Kept by design.** It walks the source tree for `settingsFlow.first()` outside UI code; reading source is the check. |
| 13 per-version reconciler pins (`ArtifactSchema38Test` ... `ArtifactChainKeySchema53Test`) and `ImportedDatabaseReconcilerSchemaTest` | **Replaced** by `ReconcilerStampedRestoreTest`: it builds a database from every exported schema since v27, runs the reconciler on it, and compares tables, columns, defaults and indexes with the newest export the way Room checks them, plus the two data backfills. Proven by breaking the reconciler three ways (index flip, a column backfill, the chain-key fill): each failed the test. |

Converting the kept pins needs a seam first: the MCP tool construction out of
`ChatApprovalController`, and a way to build `ChatVM` without `ChatService`. Until then they
stay, and the count is lowered only by real conversions.

The review also stripped the review-round tags from comments (`CommentMarkerBudgetTest` now at
0 for every family except one SQL comment inside a query string).

## Per-file notes (2026-11-09)

Every file the classifier counts (261), grouped by what stands in the way of a behaviour test. Each line says how many of the file's tests read source and which files they read; a file whose other tests are behaviour tests only needs its pinned tests converted. Generated from the test sources; regenerate after a conversion.

| Group | Files | Tests that read source |
|---|---|---|
| Not source pins | 9 | none |
| Contracts and whole-tree guards (kept by design) | 20 | 70 of 95 |
| Inside ChatService | 44 | 140 of 212 |
| Compose screens and components | 79 | 226 of 318 |
| Android components | 36 | 87 of 165 |
| Generation loop | 9 | 16 of 46 |
| Plain classes | 64 | 104 of 364 |

### Not source pins (9)

These read files the test wrote itself, test fixtures, or the exported schemas on the test classpath. The classifier counts any file containing both `readText()` and `File(` (`ReconcilerStampedRestoreTest` matches only because the reconciler function is named `reconcileDatabaseFile(`), so they are listed here, but there is nothing to convert. Fixing the classifier would take them off the count; that is a change to the metric, so it is left for its own reviewed commit.

- `ai/provider/stream/StreamTraceReplayTest.kt`
- `rikkahub/data/ai/tools/local/ArchiveToolsTest.kt`
- `rikkahub/data/ai/tools/local/FileBatchToolsTest.kt`
- `rikkahub/data/ai/tools/local/FileManagerToolTest.kt`
- `rikkahub/data/ai/tools/local/WriteFileAtomicallyTest.kt`
- `rikkahub/data/db/ReconcilerStampedRestoreTest.kt`
- `rikkahub/data/sync/PendingRestoreTest.kt`
- `workspace/RootfsInstallerTest.kt`
- `workspace/WorkspaceHttpServerTest.kt`

### Contracts and whole-tree guards (kept by design) (20)

They check a manifest, resource, build file, bundled asset, Room schema or doc, or walk every source file for a rule (no hand-set `Accept-Encoding`, every ViewModel registered, no `settingsFlow.first()` outside UI code). Reading the file is the check.

- `rikkahub/BootRestoreGateCoverageTest.kt`: 5 of 5 tests; reads AxonApp.kt, RouteActivity.kt, ExternalAutomationDispatcher.kt, ForgeEngine.kt and 15 more
- `rikkahub/data/ai/ProviderListModelsHygieneTest.kt`: 3 of 3 tests
- `rikkahub/data/ai/net/NetworkConfigPinningTest.kt`: 5 of 5 tests; reads DefaultProviders.kt, network_security_config.xml
- `rikkahub/data/ai/tools/ParallelSafeCandidatesTest.kt`: 5 of 5 tests
- `rikkahub/data/ai/tools/ToolPolicyMetadataTest.kt`: 6 of 10 tests; reads tool-surface.md
- `rikkahub/data/ai/tools/ToolSchemaArrayItemsTest.kt`: 4 of 4 tests
- `rikkahub/data/db/ForkReconcilerCoverageTest.kt`: 2 of 4 tests; reads Room schemas
- `rikkahub/di/KoinViewModelRegistrationTest.kt`: 1 of 1 tests; reads ViewModelModule.kt
- `rikkahub/docs/ReleasesTablePinTest.kt`: 1 of 1 tests; reads build.gradle.kts, releases.md
- `rikkahub/platform/CommentMarkerBudgetTest.kt`: 2 of 4 tests; reads README.md, distribution-and-permissions.md, threat-model.md, tool-surface.md
- `rikkahub/platform/DependencyIntegrityTest.kt`: 2 of 2 tests; reads build.gradle.kts
- `rikkahub/platform/FossFlavorTest.kt`: 4 of 4 tests; reads build.gradle.kts, AndroidManifest.xml, distribution-and-permissions.md
- `rikkahub/platform/ModuleBoundaryTest.kt`: 11 of 11 tests; reads build.gradle.kts, StreamRetryBudget.kt, AgentLogSink.kt, AgentMemory.kt and 9 more
- `rikkahub/platform/SourcePinBudgetTest.kt`: 2 of 2 tests
- `rikkahub/platform/WebModulePackageTest.kt`: 3 of 3 tests; reads WebServerManager.kt, Entry.kt
- `rikkahub/skills/SkillZipImporterTest.kt`: 1 of 15 tests; reads SKILL.md, README.md
- `rikkahub/ui/ArtifactConversationWiringTest.kt`: 3 of 3 tests; reads build.gradle.kts, NavContext.kt, ChatPage.kt
- `search/SearchDecodeRetryableTest.kt`: 3 of 6 tests; reads SearchFailures.kt
- `search/SearchProviderHardeningPinsTest.kt`: 6 of 6 tests; reads BingSearchService.kt, DuckDuckGoSearchService.kt, SearchFailures.kt, TinyfishSearchService.kt and 1 more

### Inside ChatService (44)

They pin calls inside `ChatService` or `service/chat/`. A `ChatService` can now be built in a JVM test with `ChatEngineRig` (`docs/references/chat-engine-test-rig.md`, 2026-11-17: the app's Koin modules over an in-memory Room database), so these pins can be converted to behaviour tests one by one.

- `rikkahub/data/ai/MemoryInjectionCapTest.kt`: 2 of 12 tests; reads AppAgentMemory.kt, GenerationLoop.kt, ChatService.kt
- `rikkahub/data/ai/ReplanPlanningTest.kt`: 1 of 6 tests; reads GenerationLoop.kt, ChatService.kt
- `rikkahub/data/ai/SmartRoutingWiringTest.kt`: 3 of 3 tests; reads PreferencesStore.kt, ChatService.kt, SettingModelPage.kt, strings.xml
- `rikkahub/data/ai/UserProfileTest.kt`: 2 of 7 tests; reads AppAgentMemory.kt, ChatService.kt, AssistantMemoryPage.kt
- `rikkahub/data/ai/mcp/McpAssistantScopingTest.kt`: 2 of 5 tests; reads McpControlTools.kt, ChatToolFactory.kt, LocalTools.kt, ChatService.kt and 1 more
- `rikkahub/data/ai/mcp/McpDispatchableNameTest.kt`: 1 of 4 tests; reads McpSessionRegistry.kt, McpControlTools.kt, ChatApprovalController.kt
- `rikkahub/data/ai/mcp/McpReadOnlyPolicyTest.kt`: 1 of 5 tests; reads McpControlTools.kt, ChatApprovalController.kt, SettingMcpPage.kt
- `rikkahub/data/ai/media/MediaSpendLedgerTest.kt`: 1 of 4 tests; reads CostGuardTools.kt, LocalTools.kt, ChatService.kt, ChatNotificationController.kt
- `rikkahub/data/ai/memory/MemoryDigestTest.kt`: 1 of 3 tests; reads AxonApp.kt, ChatService.kt
- `rikkahub/data/ai/memory/MemoryRevisionWiringTest.kt`: 10 of 10 tests; reads AppAgentMemory.kt, GenerationPrompts.kt, MemoryExtractor.kt, PreferencesStore.kt and 7 more
- `rikkahub/data/ai/tools/ConversationToolsWiringTest.kt`: 3 of 3 tests; reads ConversationTools.kt, SkillsTools.kt, ChatApprovalController.kt
- `rikkahub/data/ai/tools/UnattendedPolicyConsumersTest.kt`: 5 of 5 tests; reads GenerationLoop.kt, ToolApprovalDefaults.kt, ChatService.kt, DirectModeActionRunner.kt and 1 more
- `rikkahub/data/preferences/ScreenPackageGrantTest.kt`: 2 of 6 tests; reads ChatService.kt, ChatApprovalController.kt, ChatMessageTools.kt, strings.xml
- `rikkahub/data/repository/MemoryLexicalOverlapTest.kt`: 1 of 6 tests; reads MemoryRepository.kt, ChatAuxJobController.kt
- `rikkahub/data/repository/RecallFloorTest.kt`: 2 of 8 tests; reads MemoryRepository.kt, ChatService.kt
- `rikkahub/incognito/IncognitoGatesTest.kt`: 6 of 6 tests; reads AppDatabase.kt, MessageEmbeddingDao.kt, ConversationEntity.kt, MessageFtsManager.kt and 12 more
- `rikkahub/launcher/LauncherSurfacesTest.kt`: 3 of 3 tests; reads AndroidManifest.xml, AxonApp.kt, ChatService.kt, NewChatTileService.kt and 4 more
- `rikkahub/research/ResearchDigestsTest.kt`: 2 of 2 tests; reads ResearchTool.kt, ToolApprovalDefaults.kt, ToolPolicyMetadata.kt, ResearchDigestJob.kt and 3 more
- `rikkahub/room/RoomPersistenceTest.kt`: 1 of 8 tests; reads ChatService.kt
- `rikkahub/room/RoomUiWiringTest.kt`: 6 of 6 tests; reads GenerationLoop.kt, ChatService.kt, ChatMessage.kt, ChatList.kt and 2 more
- `rikkahub/service/ApprovalStatsWiringTest.kt`: 2 of 2 tests; reads AppModule.kt, ChatService.kt, ChatApprovalController.kt
- `rikkahub/service/ChatDurabilityTest.kt`: 4 of 5 tests; reads MessageNodeDAO.kt, ConversationRepository.kt, ChatService.kt, ChatApprovalController.kt and 1 more
- `rikkahub/service/ChatLifecycleGuardTest.kt`: 6 of 6 tests; reads ChatService.kt
- `rikkahub/service/ChatNotificationActionReceiverTest.kt`: 4 of 4 tests; reads AndroidManifest.xml, ChatNotificationActionReceiver.kt, ChatService.kt, CommitmentNudgeWorker.kt and 2 more
- `rikkahub/service/ChatServiceSplitPinsTest.kt`: 11 of 11 tests; reads MemoryRepository.kt, BackupBrowser.kt, ChatService.kt, ChatApprovalController.kt and 5 more
- `rikkahub/service/CronApprovalParkingTest.kt`: 3 of 5 tests; reads Room schemas, AndroidManifest.xml, AppDatabase.kt, CronApprovalDao.kt and 5 more
- `rikkahub/service/DeleteCancellationWiringTest.kt`: 5 of 5 tests; reads AxonApp.kt, ConversationRepository.kt, ChatService.kt, ChatConversationMutationController.kt and 4 more
- `rikkahub/service/EmbeddingResolutionTest.kt`: 1 of 2 tests; reads ChatService.kt, ChatSupportFunctions.kt
- `rikkahub/service/ForkTitleProvenanceTest.kt`: 3 of 3 tests; reads ChatService.kt, ChatSupportFunctions.kt, ChatPage.kt, strings.xml
- `rikkahub/service/HeadlessPrepareWiringTest.kt`: 3 of 3 tests; reads ChatService.kt, ChatAuxJobController.kt
- `rikkahub/service/PanelThreadTest.kt`: 4 of 4 tests; reads ChatService.kt, ChatConversationMutationController.kt, ChatPage.kt, ChatVM.kt and 2 more
- `rikkahub/service/Phase8WiringTest.kt`: 4 of 5 tests; reads AxonApp.kt, ChatService.kt, MessageQueue.kt, ChatApprovalController.kt and 1 more
- `rikkahub/service/RerunToolTimeoutTest.kt`: 1 of 3 tests; reads ChatApprovalController.kt
- `rikkahub/service/ScheduledRunStripTest.kt`: 1 of 4 tests; reads ChatService.kt, CronJobWorker.kt
- `rikkahub/service/SessionDispatcherWiringTest.kt`: 1 of 1 tests; reads ChatService.kt
- `rikkahub/service/SubAgentStopCascadeWiringTest.kt`: 2 of 2 tests; reads AppModule.kt, ChatService.kt
- `rikkahub/service/SuccessNotificationWiringTest.kt`: 2 of 2 tests; reads ChatService.kt, CronJobWorker.kt, NotificationUtil.kt
- `rikkahub/subagent/SubAgentTelemetryWiringTest.kt`: 3 of 3 tests; reads ChatService.kt, SubAgentEngine.kt
- `rikkahub/subagent/SubAgentToolScopesTest.kt`: 3 of 6 tests; reads ChatService.kt, ChatApprovalController.kt, SubAgentEngine.kt
- `rikkahub/ui/pages/assistant/detail/CompanionWiringTest.kt`: 4 of 4 tests; reads RouteActivity.kt, CompanionStore.kt, ChatService.kt, CronJobWorker.kt and 2 more
- `rikkahub/ui/pages/chat/DeleteUndoWiringTest.kt`: 10 of 10 tests; reads PreferencesStore.kt, ConversationRepository.kt, ChatService.kt, ChatInput.kt and 11 more
- `rikkahub/ui/pages/chat/PanelWiringTest.kt`: 3 of 3 tests; reads ChatService.kt, ChatConversationMutationController.kt, ChatPage.kt, ChatVM.kt and 2 more
- `rikkahub/ui/pages/commitments/CommitmentsWiringTest.kt`: 4 of 4 tests; reads RouteActivity.kt, DataSourceModule.kt, ViewModelModule.kt, ChatService.kt and 4 more
- `rikkahub/utils/PrivacyPackTest.kt`: 1 of 3 tests; reads RouteActivity.kt, PreferencesStore.kt, CommitmentNudgeWorker.kt, CronJobWorker.kt and 3 more

### Compose screens and components (79)

They pin wiring in a screen or component (a callback passed through, a state key, a toast). Converting needs a Robolectric Compose test that renders the screen; most screens take Koin ViewModels, so each needs a fake-ViewModel seam first.

- `locallm/ModelDownloadIntegrityTest.kt`: 3 of 11 tests; reads ProviderConfigure.kt, SettingLocalLlmViewModel.kt, LlamaCppCatalog.kt, ModelInstall.kt and 1 more
- `locallm/OversizedModelGateTest.kt`: 4 of 5 tests; reads ProviderConfigure.kt, strings.xml, LocalRuntimePreferences.kt, LiteRtProvider.kt and 1 more
- `rikkahub/SearchStackWiringTest.kt`: 4 of 4 tests; reads AxonApp.kt, PreferencesStore.kt, SettingSearchPage.kt
- `rikkahub/assist/AssistManifestContractTest.kt`: 5 of 5 tests; reads AndroidManifest.xml, RikkaAssistService.kt, AssistActivity.kt, interaction_service.xml and 1 more
- `rikkahub/data/ai/PlanLiveWiringTest.kt`: 2 of 3 tests; reads UIMessageAnnotation.kt, GenerationLoop.kt, ChatMessage.kt
- `rikkahub/data/ai/StyleSignalsTest.kt`: 1 of 6 tests; reads GenerationLoop.kt, Assistant.kt, AssistantDetailPage.kt
- `rikkahub/data/ai/mcp/McpC23bWiringTest.kt`: 4 of 4 tests; reads McpControlTools.kt, SettingMcpPage.kt, McpServerDetailPage.kt
- `rikkahub/data/ai/memory/MemoryCurationWiringTest.kt`: 5 of 5 tests; reads MemoryRepository.kt, AssistantVM.kt, AssistantDetailVM.kt
- `rikkahub/data/ai/memory/MemoryUxTruthTest.kt`: 4 of 5 tests; reads GenerationPrompts.kt, MemoryTools.kt, ToolApprovalDefaults.kt, AssistantDetailVM.kt and 2 more
- `rikkahub/data/ai/memory/RecallSignalsTest.kt`: 1 of 6 tests; reads UIMessageAnnotation.kt, GenerationLoop.kt, MemoryRepository.kt, MemoryRecallSheet.kt and 1 more
- `rikkahub/data/ai/research/ResearchC25WiringTest.kt`: 3 of 3 tests; reads ResearchProgressBus.kt, ResearchTool.kt, ChatSupportFunctions.kt, CitationResolution.kt and 1 more
- `rikkahub/data/ai/research/SearchResearchHardeningTest.kt`: 3 of 4 tests; reads DeepResearchEngine.kt, SearchTools.kt, MemoryRepository.kt, ChatMessage.kt and 2 more
- `rikkahub/data/ai/tools/local/MediaGenToolsWiringTest.kt`: 6 of 6 tests; reads LocalTools.kt, ToolApprovalDefaults.kt, EditImageTool.kt, GenerateImageTool.kt and 2 more
- `rikkahub/data/ai/transformers/PlaceholderCacheTest.kt`: 4 of 5 tests; reads GenerationLoop.kt, PlaceholderTransformer.kt, PreferencesStore.kt, SettingPreferencesGeneralPage.kt and 1 more
- `rikkahub/data/chat/ChatDraftWiringTest.kt`: 2 of 2 tests; reads BackupManager.kt, DataSourceModule.kt, ViewModelModule.kt, ChatVM.kt
- `rikkahub/data/db/CommitmentNudgeSchema46Test.kt`: 1 of 1 tests; reads AxonApp.kt, IntentRoutes.kt, RouteActivity.kt, CommitmentNudgeWorker.kt and 2 more
- `rikkahub/data/favorite/FavoriteReclaimTest.kt`: 1 of 6 tests; reads ConversationRepository.kt, FavoriteVM.kt
- `rikkahub/data/repository/MemoryRepositoryWritePathTest.kt`: 1 of 24 tests; reads AppAgentMemory.kt, MemoryTools.kt, AssistantDetailVM.kt
- `rikkahub/data/sync/AutoSnapshotListTest.kt`: 1 of 3 tests; reads ImportExportTab.kt
- `rikkahub/data/sync/BackupHygienePinsTest.kt`: 4 of 4 tests; reads ExportSerializer.kt, BackupManager.kt, S3Sync.kt, WebDavSync.kt and 2 more
- `rikkahub/data/sync/RestorePreviewTest.kt`: 1 of 3 tests; reads BackupVM.kt, ImportExportTab.kt, strings.xml
- `rikkahub/di/McpRegistryBindingTest.kt`: 1 of 1 tests; reads McpManager.kt, DataSourceModule.kt, McpServerDetailPage.kt
- `rikkahub/di/TtsControllerBindingTest.kt`: 1 of 1 tests; reads AppModule.kt, TTS.kt
- `rikkahub/perf/PerfC33WiringTest.kt`: 3 of 3 tests; reads AxonApp.kt, BudgetAlertStateStore.kt, LocalTools.kt, Emoji.kt and 1 more
- `rikkahub/platform/DocDriftTest.kt`: 8 of 8 tests; reads build.gradle.kts, README.md, GenerationLoop.kt, SystemPromptBuilder.kt and 13 more
- `rikkahub/platform/PlatformHardeningTest.kt`: 9 of 10 tests; reads distribution-and-permissions.md, AndroidManifest.xml, Entry.kt, RouteActivity.kt and 9 more
- `rikkahub/runs/AutomationControlTest.kt`: 4 of 4 tests; reads PreferencesStore.kt, ImportExportTab.kt, RunsFormat.kt, RunsViewModel.kt and 2 more
- `rikkahub/service/AutomationGatesTest.kt`: 1 of 5 tests; reads CronJobTool.kt, CronJobScheduler.kt, ScheduledJobsScreen.kt
- `rikkahub/service/ErrorScopeTest.kt`: 1 of 2 tests; reads ErrorCard.kt, ChatVM.kt
- `rikkahub/service/VoiceC27WiringTest.kt`: 4 of 4 tests; reads VoiceSessionForegroundService.kt, ChatInput.kt, ChatPage.kt, VoiceSessionController.kt and 9 more
- `rikkahub/share/ShareIntakeTest.kt`: 2 of 2 tests; reads AndroidManifest.xml, RouteActivity.kt, ShareHandlerPage.kt
- `rikkahub/skills/js/SkillSecretsEditorWiringTest.kt`: 4 of 4 tests; reads AppModule.kt, ViewModelModule.kt, RunJsTool.kt, SkillDetailPage.kt and 1 more
- `rikkahub/subagent/SubAgentResultPartTest.kt`: 1 of 4 tests; reads GenerationLoop.kt, SubAgentEngine.kt, ChatMessage.kt, strings.xml
- `rikkahub/ui/MainThreadIoPinsTest.kt`: 2 of 2 tests; reads ChatInput.kt, ChatMessageEditedFiles.kt
- `rikkahub/ui/ScaffoldBottomBarInsetsTest.kt`: 2 of 2 tests; reads BrowserAiStripe.kt, ChatInput.kt, ScheduledJobDetailScreen.kt, WorkflowDetailScreen.kt
- `rikkahub/ui/SurfaceErrorStatesTest.kt`: 4 of 4 tests; reads FavoritePage.kt, FavoriteVM.kt, HistoryPage.kt, HistoryVM.kt and 4 more
- `rikkahub/ui/ThemeAndChipHonestyTest.kt`: 5 of 5 tests; reads ChatInput.kt, ReasoningPicker.kt, ChatMessageBranch.kt, DiffView.kt and 6 more
- `rikkahub/ui/UiTailWiringTest.kt`: 4 of 4 tests; reads HighlightCodeBlock.kt, AssistantMemoryPage.kt, MemoryDetailSheet.kt, RunsPage.kt and 3 more
- `rikkahub/ui/activity/AssistKeyguardGateTest.kt`: 1 of 2 tests; reads AssistActivity.kt
- `rikkahub/ui/activity/QuickActionGateTest.kt`: 7 of 7 tests; reads AndroidManifest.xml, RouteActivity.kt, ExternalAutomationActivity.kt, QuickActionCallerGate.kt and 8 more
- `rikkahub/ui/components/ai/ChatInputImeSendRoutingTest.kt`: 2 of 2 tests; reads ChatInput.kt
- `rikkahub/ui/components/ai/completion/ComposerCompletionWiringTest.kt`: 2 of 2 tests; reads ChatInput.kt, ConversationCompletionProvider.kt, QuickMessageCompletionProvider.kt, ChatPage.kt
- `rikkahub/ui/components/message/AskPanelEntryWiringTest.kt`: 1 of 1 tests; reads ChatMessage.kt, ChatMessageActions.kt, ChatList.kt, ChatPage.kt
- `rikkahub/ui/components/message/PlanToolLinkTest.kt`: 2 of 2 tests; reads ChatMessage.kt, ChatMessageCot.kt, ChatMessageTools.kt
- `rikkahub/ui/components/message/ReasoningScrollThrottleTest.kt`: 0 of 4 tests; reads ChatMessageReasoning.kt
- `rikkahub/ui/components/message/tools/DeepResearchToolUITest.kt`: 2 of 2 tests; reads ResearchTool.kt, BuiltinToolUIs.kt, ToolUI.kt
- `rikkahub/ui/components/ui/AccessibilityDialogWiringTest.kt`: 2 of 2 tests; reads RouteActivity.kt, AccessibilityRequiredDialog.kt, SettingAccessibilityPage.kt, WorkflowsScreen.kt and 1 more
- `rikkahub/ui/pages/artifact/ArtifactUndoWiringTest.kt`: 4 of 4 tests; reads ArtifactDAO.kt, ArtifactRepository.kt, ArtifactPage.kt, ArtifactVM.kt
- `rikkahub/ui/pages/artifact/ArtifactWiringTest.kt`: 8 of 8 tests; reads RouteActivity.kt, ArtifactDAO.kt, RepositoryModule.kt, ViewModelModule.kt and 6 more
- `rikkahub/ui/pages/assistant/AssistantCloneLifecycleTest.kt`: 2 of 2 tests; reads AssistantVM.kt, SettingProviderDetailPage.kt
- `rikkahub/ui/pages/chat/RegenDiffTest.kt`: 1 of 7 tests; reads ChatPage.kt, ChatVM.kt, strings.xml
- `rikkahub/ui/pages/chat/WallpaperPersistWiringTest.kt`: 1 of 1 tests; reads ChatVM.kt
- `rikkahub/ui/pages/chat/WallpaperWiringTest.kt`: 3 of 3 tests; reads AppDatabaseFactory.kt, ConversationEntity.kt, Migration_44_45.kt, Conversation.kt and 4 more
- `rikkahub/ui/pages/entities/EntitiesWiringTest.kt`: 3 of 3 tests; reads RouteActivity.kt, MemoryDAO.kt, MemoryRepository.kt, ViewModelModule.kt and 2 more
- `rikkahub/ui/pages/extensions/skills/SkillImportCapsTest.kt`: 5 of 5 tests; reads SkillManager.kt, SkillUrlImporter.kt, SkillsVM.kt
- `rikkahub/ui/pages/history/HistoryDeleteMenuTest.kt`: 2 of 2 tests; reads HistoryPage.kt, strings.xml
- `rikkahub/ui/pages/research/ResearchHistoryWiringTest.kt`: 4 of 6 tests; reads RouteActivity.kt, ResearchHistoryPage.kt, strings.xml
- `rikkahub/ui/pages/runs/RunCenterWiringTest.kt`: 3 of 3 tests; reads IntentRoutes.kt, RouteActivity.kt, ChatGenerationForegroundService.kt, RunsFormat.kt and 5 more
- `rikkahub/ui/pages/search/SearchArtifactsWiringTest.kt`: 3 of 3 tests; reads ArtifactDAO.kt, SearchPage.kt, SearchVM.kt
- `rikkahub/ui/pages/search/SearchFilesWiringTest.kt`: 2 of 2 tests; reads FileSearchService.kt, SearchPage.kt, SearchVM.kt
- `rikkahub/ui/pages/search/SearchJobsWiringTest.kt`: 2 of 2 tests; reads SearchPage.kt, SearchVM.kt
- `rikkahub/ui/pages/search/SearchRunsWiringTest.kt`: 3 of 3 tests; reads AgentRunDao.kt, AgentRunRepository.kt, SearchPage.kt, SearchVM.kt
- `rikkahub/ui/pages/setting/ApprovalSuggestionsWiringTest.kt`: 2 of 2 tests; reads SettingToolApprovalsPage.kt
- `rikkahub/ui/pages/setting/SearchCurationWiringTest.kt`: 4 of 5 tests; reads DeepResearchEngine.kt, SearchTools.kt, PreferencesStore.kt, SettingSearchPage.kt
- `rikkahub/ui/pages/setting/SearchSettingsResidualsTest.kt`: 3 of 3 tests; reads PreferencesStore.kt, SettingSearchDetailPage.kt, SettingSearchPage.kt
- `rikkahub/ui/pages/setting/SubAgentsToolbarInsetsTest.kt`: 1 of 1 tests; reads SettingSubAgentsPage.kt
- `rikkahub/ui/pages/setting/VideoGenSeedingTest.kt`: 1 of 4 tests; reads SettingVideoGenPage.kt
- `rikkahub/ui/pages/setting/doctor/DoctorBundleWiringTest.kt`: 3 of 3 tests; reads DoctorScreen.kt, DoctorViewModel.kt, strings.xml
- `rikkahub/ui/pages/setting/scheduledjobs/DailyBriefWiringTest.kt`: 3 of 3 tests; reads DailyBriefJob.kt, ScheduledJobsScreen.kt, ScheduledJobsViewModel.kt
- `rikkahub/ui/pages/timeline/RecapWiringTest.kt`: 3 of 3 tests; reads AgentRunDao.kt, ArtifactDAO.kt, CommitmentDao.kt, ConversationDAO.kt and 6 more
- `rikkahub/ui/pages/timeline/TimelineWiringTest.kt`: 3 of 3 tests; reads RouteActivity.kt, ViewModelModule.kt, TimelinePage.kt, TimelineVM.kt and 1 more
- `rikkahub/utils/QuickEntryTest.kt`: 5 of 10 tests; reads AndroidManifest.xml, RouteActivity.kt, VoiceTileService.kt, ChatPage.kt and 2 more
- `rikkahub/videogen/VideoGenAtomicityWiringTest.kt`: 4 of 4 tests; reads GenerateVideoTool.kt, GenMediaDAO.kt, DeveloperPage.kt, ImgGenVM.kt and 1 more
- `rikkahub/web/ConversationSearchScopeTest.kt`: 4 of 4 tests; reads SettingWebPage.kt, ConversationRoutes.kt, strings.xml, web-companion.md
- `rikkahub/web/PairingCodesTest.kt`: 1 of 7 tests; reads SettingWebPage.kt, WebApiModule.kt
- `rikkahub/workflow/OperateWiringTest.kt`: 3 of 3 tests; reads WorkflowEngine.kt, Workflow.kt, OperateSessionSheet.kt, WorkflowDetailScreen.kt and 2 more
- `rikkahub/workflow/WorkflowWaitsTest.kt`: 1 of 3 tests; reads WorkflowEngine.kt, Workflow.kt, WorkflowJson.kt, RecordWorkflowSheet.kt
- `rikkahub/workflow/record/RecordNotificationWiringTest.kt`: 1 of 2 tests; reads AxonApp.kt, RouteActivity.kt, RecordNotifier.kt, ScreenRecorder.kt and 2 more
- `rikkahub/workflow/record/RecordWiringTest.kt`: 3 of 3 tests; reads RikkaAccessibilityService.kt, WorkflowsScreen.kt, WorkflowsViewModel.kt, strings.xml and 1 more

### Android components (36)

Workers, receivers, services, the app class and DI modules. Converting needs a Robolectric or WorkManager-testing harness around each component.

- `rikkahub/CronRunSweepWiringTest.kt`: 4 of 4 tests; reads AxonApp.kt, ScheduledJobRunDao.kt, CronBootReceiver.kt, CronJobWorker.kt
- `rikkahub/StartupRestoreGateTest.kt`: 3 of 3 tests; reads AxonApp.kt
- `rikkahub/automation/IntegrationsC30WiringTest.kt`: 5 of 5 tests; reads ExternalAutomationDispatcher.kt, TermuxTool.kt, WebApiModule.kt, WebAuthGate.kt and 2 more
- `rikkahub/data/ai/exec/ExecJobWiringTest.kt`: 7 of 7 tests; reads AxonApp.kt, LocalTools.kt, ToolPolicyMetadata.kt, ExecJobTools.kt and 2 more
- `rikkahub/data/ai/memory/MemoryEmbeddingGuardTest.kt`: 1 of 2 tests; reads MemoryEmbeddingService.kt
- `rikkahub/data/ai/memory/MemoryRetrievalWiringTest.kt`: 5 of 5 tests; reads GenerationLoop.kt, GenerationPrompts.kt, MessageEmbeddingService.kt, RecallSignals.kt and 3 more
- `rikkahub/data/ai/research/ResearchDatesTest.kt`: 1 of 7 tests; reads DeepResearchEngine.kt, SearXNGService.kt, WebExtractor.kt
- `rikkahub/data/forge/ForgeWiringTest.kt`: 5 of 5 tests; reads AxonApp.kt
- `rikkahub/data/repository/MemoryWriteTransactionTest.kt`: 4 of 4 tests; reads MemoryRepository.kt, RepositoryModule.kt
- `rikkahub/data/sync/BackupHardeningTest.kt`: 2 of 6 tests; reads AxonApp.kt, BackupBrowser.kt, BackupManager.kt
- `rikkahub/data/sync/PortableCredentialsTest.kt`: 1 of 5 tests; reads AxonApp.kt, CredentialPaths.kt, BackupManager.kt, PendingRestore.kt and 1 more
- `rikkahub/data/timeline/TimelineKoinWiringTest.kt`: 1 of 1 tests; reads DataSourceModule.kt
- `rikkahub/data/timeline/TimelineRepositoryTest.kt`: 1 of 4 tests; reads DataSourceModule.kt
- `rikkahub/di/ProviderHttpProxyWiringTest.kt`: 3 of 3 tests; reads DataSourceModule.kt
- `rikkahub/di/SearchHttpClientTimeoutTest.kt`: 2 of 2 tests; reads DataSourceModule.kt
- `rikkahub/platform/AppStartupBudgetTest.kt`: 1 of 3 tests; reads AxonApp.kt
- `rikkahub/platform/LoggingConfigInjectionTest.kt`: 1 of 2 tests; reads AxonApp.kt, AppModule.kt, LoggingConfig.kt
- `rikkahub/service/BackgroundBootWiringTest.kt`: 6 of 6 tests; reads IntentRoutes.kt, RouteActivity.kt, DataSourceModule.kt, ChatNotificationActionReceiver.kt and 4 more
- `rikkahub/service/CatchupPlannerTest.kt`: 1 of 11 tests; reads AndroidManifest.xml, CronBootReceiver.kt
- `rikkahub/service/CommitmentNudgeSelectionTest.kt`: 1 of 6 tests; reads CommitmentNudgeWorker.kt
- `rikkahub/service/CronCostGuardsTest.kt`: 1 of 6 tests; reads CronJobTool.kt, AppDatabase.kt, ImportedDatabaseReconciler.kt, ScheduledJobEntity.kt and 1 more
- `rikkahub/service/CronJobWorkerReplayGuardTest.kt`: 1 of 19 tests; reads CronJobWorker.kt
- `rikkahub/service/CronReplyReceiverTest.kt`: 1 of 4 tests; reads AndroidManifest.xml, CronJobWorker.kt, CronReplyReceiver.kt
- `rikkahub/service/ExactAlarmSchedulingTest.kt`: 3 of 3 tests; reads AndroidManifest.xml, CronExactAlarmReceiver.kt, CronJobScheduler.kt, ExactAlarmScheduler.kt
- `rikkahub/service/NotificationCompletionHygieneTest.kt`: 3 of 3 tests; reads MediaPlaybackService.kt, VideoGenNotifier.kt, VideoGenPollWorker.kt
- `rikkahub/service/OrphanedHeadlessRunsTest.kt`: 2 of 5 tests; reads AxonApp.kt, strings.xml
- `rikkahub/service/TelegramBotReviveTest.kt`: 1 of 2 tests; reads TelegramBotHealthWorker.kt
- `rikkahub/service/TtsAndThermalPolicyTest.kt`: 4 of 4 tests; reads ChatGenerationForegroundService.kt, ThermalPauseGuard.kt, TtsMediaSession.kt, AudioPlayer.kt
- `rikkahub/subagent/SubAgentRunRecoveryTest.kt`: 1 of 3 tests; reads SubAgentRunRecovery.kt, AxonApp.kt
- `rikkahub/videogen/VideoGenPollBoundsTest.kt`: 1 of 2 tests; reads VideoGenPollWorker.kt
- `rikkahub/web/DeviceConfirmationWiringTest.kt`: 3 of 3 tests; reads AndroidManifest.xml, AxonApp.kt, DeviceConfirmationReceiver.kt, WebApiModule.kt and 3 more
- `rikkahub/web/WebApiHardeningTest.kt`: 2 of 9 tests; reads Entry.kt, WebApiModule.kt, WebAuthGate.kt
- `rikkahub/workflow/execution/WorkflowRunLifecycleTest.kt`: 6 of 6 tests; reads AndroidManifest.xml, AxonApp.kt, BackgroundRunForeground.kt, CronJobWorker.kt and 7 more
- `search/CustomJsSearchLimitsTest.kt`: 1 of 1 tests; reads CustomJsSearchService.kt
- `search/PublishedDateSurfacingTest.kt`: 1 of 1 tests; reads JinaSearchService.kt, MetasoSearchService.kt
- `search/SearchEngineGateTest.kt`: 1 of 3 tests; reads BingSearchService.kt, DuckDuckGoSearchService.kt, SearchChain.kt

### Generation loop (9)

Wiring inside `GenerationLoop`. Convertible with the existing `GenerationLoopHarness`; this is the cheapest group to convert next.

- `rikkahub/data/ai/AgentTurnScopeTest.kt`: 3 of 6 tests; reads GenerationLoop.kt, AppLauncherTool.kt, FindNodeTool.kt, GlobalActionTool.kt and 4 more
- `rikkahub/data/ai/ContextWireEmitTest.kt`: 1 of 4 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/GenerationLoopResilienceGuardTest.kt`: 3 of 3 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/GenerationLoopStopReasonTest.kt`: 1 of 12 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/ParallelToolFlagsTest.kt`: 3 of 4 tests; reads GenerationLoop.kt, SearchTools.kt, WebExtractTool.kt, WebFetchTool.kt
- `rikkahub/data/ai/ParallelToolPolicyTest.kt`: 1 of 5 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/ProviderRetryBudgetTest.kt`: 1 of 1 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/ToolBudgetEnvelopeTest.kt`: 1 of 3 tests; reads GenerationLoop.kt
- `rikkahub/data/ai/ToolOutputSpillTest.kt`: 2 of 8 tests; reads GenerationLoop.kt

### Plain classes (64)

The checked step is a private detail of an ordinary class (a provider request, DAO SQL, a tool guard). Convertible once that step is a function the test can call.

- `ai/provider/providers/StreamIntegrityTest.kt`: 1 of 3 tests; reads ClaudeProvider.kt, GoogleProvider.kt, ChatCompletionsAPI.kt
- `ai/provider/providers/google/GoogleProviderPromptBlockOrderTest.kt`: 2 of 2 tests; reads GoogleProvider.kt
- `ai/util/KeyRouletteFailedKeyTest.kt`: 1 of 8 tests; reads ClaudeProvider.kt, GoogleProvider.kt
- `rikkahub/ScreenSerializationGuardTest.kt`: 1 of 1 tests; reads RouteActivity.kt
- `rikkahub/assist/ScreenContextWiringTest.kt`: 2 of 2 tests; reads RouteActivity.kt, ScreenContextCapture.kt, strings.xml, shortcuts.xml
- `rikkahub/browser/RenderReaderGuardTest.kt`: 2 of 5 tests; reads HeadlessBrowserSession.kt, RenderReader.kt
- `rikkahub/data/ai/AiBodyBoundsTest.kt`: 2 of 2 tests; reads ClaudeProvider.kt, GoogleProvider.kt, ServiceAccountTokenProvider.kt, ChatCompletionsAPI.kt and 8 more
- `rikkahub/data/ai/mcp/McpOAuthEndpointWiringTest.kt`: 3 of 3 tests; reads OAuthHttpClient.kt, McpOAuthCoordinator.kt, McpOAuthDiscoveryClient.kt
- `rikkahub/data/ai/mcp/McpResultBoundsTest.kt`: 1 of 4 tests; reads McpManager.kt
- `rikkahub/data/ai/mcp/McpTransportRedirectPolicyTest.kt`: 1 of 1 tests; reads McpManager.kt
- `rikkahub/data/ai/mcp/control/McpUpdatePreservationTest.kt`: 1 of 5 tests; reads McpControlTools.kt
- `rikkahub/data/ai/mcp/control/McpUrlGuardHeadlessTest.kt`: 1 of 5 tests; reads McpUrlGuard.kt, ToolResultProvenance.kt
- `rikkahub/data/ai/research/DeepResearchEngineTest.kt`: 2 of 54 tests; reads DeepResearchEngine.kt
- `rikkahub/data/ai/research/SearchDeadlineResearchTest.kt`: 1 of 2 tests; reads DeepResearchEngine.kt, SearchChain.kt
- `rikkahub/data/ai/tools/ToolSearchWiringTest.kt`: 3 of 3 tests
- `rikkahub/data/ai/tools/local/ContentUriOwnProviderGuardTest.kt`: 1 of 4 tests; reads ArchiveTools.kt, FileManagerContentOps.kt, OpenFileTool.kt, WriteFileTool.kt
- `rikkahub/data/ai/tools/local/JobEditTest.kt`: 1 of 3 tests; reads LocalTools.kt, CronJobTool.kt
- `rikkahub/data/ai/tools/local/LocalToolLikeEscapeTest.kt`: 2 of 3 tests; reads CalendarTool.kt, SmsInboxTool.kt
- `rikkahub/data/ai/tools/local/PathGuardConsumersTest.kt`: 3 of 6 tests
- `rikkahub/data/ai/tools/local/ReaderHonestyPinsTest.kt`: 2 of 2 tests; reads WebExtractTool.kt, WebFetchTool.kt
- `rikkahub/data/ai/tools/local/ScheduleJobToolValidationTest.kt`: 1 of 19 tests; reads CronJobTool.kt
- `rikkahub/data/ai/tools/local/SetTextPasswordGuardTest.kt`: 2 of 2 tests; reads FindNodeTool.kt
- `rikkahub/data/ai/transformers/DocumentAsPromptTransformerTest.kt`: 1 of 4 tests; reads DocumentAsPromptTransformer.kt
- `rikkahub/data/codex/CodexGenerateTextStreamingTest.kt`: 1 of 1 tests; reads CodexProvider.kt
- `rikkahub/data/datastore/PreferencesStoreTest.kt`: 2 of 11 tests; reads PreferencesStore.kt
- `rikkahub/data/datastore/SettingsLoadedValueGuardTest.kt`: 1 of 3 tests; reads PreferencesStore.kt
- `rikkahub/data/db/AppDatabaseMigrationRegistryTest.kt`: 2 of 2 tests; reads AppDatabase.kt, AppDatabaseFactory.kt
- `rikkahub/data/db/ImportedDatabaseReconcilerTest.kt`: 4 of 11 tests; reads Room schemas, AppDatabase.kt
- `rikkahub/data/db/ReconcilerOrderingTest.kt`: 1 of 4 tests; reads Room schemas, ImportedDatabaseReconciler.kt
- `rikkahub/data/db/RoomSchema55Test.kt`: 1 of 1 tests; reads ConversationRepository.kt
- `rikkahub/data/db/dao/ScheduledJobSearchQueryTest.kt`: 2 of 3 tests; reads ScheduledJobDao.kt, ScheduledJobRepository.kt
- `rikkahub/data/db/fts/MessageFtsFallbackTest.kt`: 1 of 5 tests; reads MessageFtsManager.kt
- `rikkahub/data/grok/GrokImageUrlEgressWiringTest.kt`: 1 of 1 tests; reads GrokProvider.kt
- `rikkahub/data/preferences/TermuxPreferencesSeedTest.kt`: 1 of 1 tests; reads TermuxPreferences.kt
- `rikkahub/data/provider/GuardedFileProviderTest.kt`: 3 of 4 tests; reads AndroidManifest.xml, GuardedFileProvider.kt, file_paths.xml
- `rikkahub/data/repository/ConversationReadPathBatchingTest.kt`: 1 of 3 tests; reads ConversationDAO.kt, MessageNodeDAO.kt, ConversationRepository.kt
- `rikkahub/data/repository/EntityGraphArmTest.kt`: 1 of 3 tests; reads AppAgentMemory.kt, MemoryRepository.kt
- `rikkahub/data/repository/MemoryMergeAnchorTest.kt`: 1 of 4 tests; reads MemoryRepository.kt
- `rikkahub/data/repository/MemorySemanticRepositoryTest.kt`: 1 of 27 tests; reads MemoryDAO.kt
- `rikkahub/data/repository/MemoryWipeScopeTest.kt`: 1 of 2 tests; reads MemoryRepository.kt
- `rikkahub/data/sync/BackupCredentialMergeTest.kt`: 2 of 10 tests; reads BackupManager.kt, strings.xml
- `rikkahub/data/sync/BackupManifestAwareRestoreTest.kt`: 1 of 4 tests; reads BackupManager.kt
- `rikkahub/data/sync/MergeImportSideTablesTest.kt`: 1 of 4 tests; reads BackupBrowser.kt
- `rikkahub/data/sync/NewerBackupSchemaTest.kt`: 2 of 5 tests; reads FolderRepository.kt, BackupManager.kt
- `rikkahub/data/telegram/TelegramStreamScreenshotDefaultsTest.kt`: 3 of 4 tests; reads TelegramBotPreferences.kt, TelegramBrowserScreenshotStreamer.kt, TelegramInteractiveToolStreamer.kt, TelegramCommandHandlers.kt
- `rikkahub/di/DiDaoProvidersTest.kt`: 1 of 1 tests; reads AppDatabase.kt
- `rikkahub/di/ModelMetadataBindingTest.kt`: 1 of 1 tests; reads ModelMetadataStore.kt
- `rikkahub/platform/BuildConfigIntegrityTest.kt`: 3 of 3 tests; reads build.gradle.kts, baseline-prof.txt, rikkahub.keep, startup-baseline.md
- `rikkahub/platform/IntentRoutingTest.kt`: 1 of 4 tests; reads IntentRoutes.kt, RouteActivity.kt
- `rikkahub/platform/RouteActivityExtractionTest.kt`: 2 of 2 tests; reads RouteActivity.kt, QuickActionCallerGate.kt
- `rikkahub/service/TelegramCommandConfirmTest.kt`: 2 of 4 tests; reads TelegramCommandHandlers.kt
- `rikkahub/skills/CatalogMetaTest.kt`: 1 of 5 tests; reads SkillUrlImporter.kt
- `rikkahub/skills/FastPathRouterTest.kt`: 1 of 15 tests; reads FastPathRouter.kt
- `rikkahub/skills/SkillEgressPinningTest.kt`: 2 of 2 tests; reads RemoteSkillCatalogFetcher.kt, SkillUrlImporter.kt
- `rikkahub/skills/SkillUrlImporterTest.kt`: 3 of 32 tests; reads SkillUrlImporter.kt
- `rikkahub/skills/js/JsSkillAllowedHostsTest.kt`: 2 of 7 tests; reads JsSkillRunner.kt, RunJsTool.kt
- `rikkahub/skills/js/RunJsEnabledSkillsWiringTest.kt`: 2 of 2 tests; reads LocalTools.kt, RunJsTool.kt
- `rikkahub/skills/js/SkillEgressGuardTest.kt`: 1 of 7 tests; reads JsSkillRunner.kt
- `rikkahub/skills/js/SkillSecretsFailClosedTest.kt`: 3 of 3 tests; reads SkillSecretsStore.kt
- `rikkahub/subagent/SubAgentSetupGuardTest.kt`: 3 of 3 tests; reads SubAgentEngine.kt
- `rikkahub/utils/SqlLikeEscapesTest.kt`: 2 of 4 tests; reads ConversationDAO.kt, ScheduledJobDao.kt, ConversationRepository.kt, ScheduledJobRepository.kt
- `rikkahub/web/ConversationRouteGuardsTest.kt`: 1 of 1 tests; reads ConversationRoutes.kt
- `rikkahub/web/routes/FilesRoutesGuardTest.kt`: 1 of 8 tests; reads FilesRoutes.kt
- `rikkahub/workflow/TriggerBreadthTest.kt`: 1 of 4 tests; reads TriggerSpec.kt, WorkflowTools.kt, BroadcastTriggers.kt, TriggerRegistry.kt
