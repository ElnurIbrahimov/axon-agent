package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.4.1/P2.4.3 - source-pin budget + scaffold hygiene.
 *
 * The suite grew to 284 test files that read production source files. Source pins are the
 * right tool for wiring that cannot run on the JVM (build config, manifests, dependency
 * direction), but each one is a maintenance liability: it re-finds the repo root, matches
 * text, and can pass on stale comments. The audit target is <60 after classification; until
 * that classification lands, this test freezes the current count so growth is a reviewed
 * decision and the retirement work is visible.
 *
 * The Example*Test scaffolds (17 template files) are deleted; only the llama.cpp native
 * submodule (not our code) may still carry upstream templates. The real workspace HTTP test
 * was renamed from ExampleUnitTest to WorkspaceHttpServerTest.
 */
class SourcePinBudgetTest {

    /** Files that read production source; frozen 2026-10-19 (all module test roots). Target after P2.4.1: <60. */
    // 2026-10-22 raised 286 -> 287 for ReasoningScrollThrottleTest (ten-lens L07-P8): the
    // streaming-scroll defect exists only as Compose effect wiring, so it cannot be a behavior
    // test. Reviewed, named, and deliberately the last addition of that round.
    // 2026-10-23 raised 287 -> 290 for the deep-audit remediation: GrokImageUrlEgressWiringTest
    // and SkillEgressPinningTest (both fetchers need a live endpoint; the guard and the https
    // rule have behaviour tests), MergeImportSideTablesTest (3 of 4 cases are real-Room; the
    // fourth pins the copy wiring because driving a merge needs an archive) and one added case
    // in EphemeralScrubCoverageTest (message_fts is a runtime virtual table, invisible to that
    // file's schema-derived coverage check). The matching ledger re-freeze is 1af95b3a. This is
    // debt recorded, not resolved - the <60 retirement target is plan item 6.3.
    // 2026-10-27 raised 290 -> 291 for rooms P1: RoomSchema55Test is the newest-schema pin
    // (exported 55.json columns/defaults, DDL, reconciler hash). It cannot be a behaviour test -
    // the claim is "the committed schema export matches the migration", and ArtifactChainKeySchema53Test
    // was demoted in the same commit rather than deleted, so the file count is net +1.
    // 2026-10-28 raised 291 -> 292 for rooms P2: RoomPersistenceTest gains one source read for
    // three plumbing facts that live inside ChatService's 5k-line coroutine and cannot be driven
    // from a JVM test (the request is built from the projection; the produced turn carries its
    // speaker; all three retries forward it). The projection itself is behaviour-tested.
    // 2026-10-28 raised 292 -> 293 for rooms P4: RoomUiWiringTest pins five Compose call sites
    // (the per-message assistant lookup in ChatList, the pass-chip early return in ChatMessage,
    // the room-gated @ palette and the single sheet owner in ChatPage, and the room edits going
    // through ChatService in ChatVM). Compose rendering cannot run in :app's JVM tests - the
    // behaviour behind each pin is covered by RoomRoundSummaryTest / RoomMentionPaletteTest /
    // RoomProjectionTest, so only the call site is pinned here.
    // 2026-10-29 raised 293 -> 294 for the audit round: ArtifactConversationWiringTest scans every
    // `.save(` under ui/ by paren depth, because artifacts were saved with no conversationId at
    // every call site and nothing but a source scan can catch the next one. The behaviour half
    // (save persists the id) is a Room test, which this module cannot run.
    // 2026-10-29 raised 294 -> 295 for the room board: RoomTaskSchema56Test is the newest-schema
    // pin, and a new table has TWO creation paths to verify (Room's auto-migration for an upgrade,
    // FORK_ONLY_DDL for a stamped restore). Nothing behavioural can cover that - it is a fact about
    // source text - and the alternative is trusting that a version bump was complete.
    // 2026-11-03 lowered 295 -> 281: MigrationChainRobolectricTest runs the migration chain on the
    // JVM with real rows, so the schema pins that only asserted exported columns, hops and the
    // version number are gone (six files deleted, the rest keep their reconciler pins), and
    // PreRestoreSnapshotTest no longer reads as a pin.
    // 2026-11-09 lowered 281 -> 263: ReconcilerStampedRestoreTest runs the reconciler on a database
    // built from every exported schema since v27 and compares the result with the newest export,
    // so the per-version reconciler pins (13 files and ImportedDatabaseReconcilerSchemaTest) are
    // gone and RoomTaskSchema56Test reads its schema from the classpath. The new test still matches
    // this rule by name (`reconcileDatabaseFile(` contains `File(`); it reads no source. The other
    // 4 are earlier conversions that were never ratcheted in.
    // 2026-11-28 lowered 262 -> 258 for deep-sweep batch A. One new pin: FilesManagerChatTrashTest
    // reads SettingFilesPage.kt for the Clean toast's Undo duration and its "nothing left to
    // restore" toast, both inside Compose toaster/onClick calls that :app's JVM tests cannot run
    // (the decision behind them, CLEAN_UNDO_TOAST_MS < CHAT_TRASH_RETENTION_MS, is a behaviour
    // assert). ArchiveToolsTest was already counted and now pins writeEntryToTree and ssh_download
    // for real: a SAF DocumentFile tree and a live SSH host cannot run on the JVM.
    // ContentOverwriteTrashTest's "wt" pin became a provider behaviour test and its tree half moved
    // into ArchiveToolsTest. ReplaceCheckTest, ContentOverwriteTrashTest, FileBatchToolsTest,
    // FileManagerToolTest and PendingRestoreTest read only their own temp files, now with a
    // charset, so they no longer match. The ceiling is the real count again: 2 earlier conversions
    // were never ratcheted in.
    // 2026-12-06 lowered 258 -> 255: the English/Chinese key-for-key string test is gone (new text
    // is English only), and the ceiling is the measured count again.
    // 2026-12-06 set to 257: the test's own scan counts 257 pin files (the ledger tool counts 255).
    // 2026-12-07 lowered 257 -> 255: the room wiring pins (RoomUiWiringTest, and the ChatService
    // read in RoomPersistenceTest) are behaviour tests now (RoomPassMarkerRenderTest,
    // RoomWireViewScenarioTest).
    // 2026-12-22 lowered 253 -> 248: the checks on the text of a chat turn are behaviour tests now
    // (the Turn*ScenarioTest classes); the ceiling is the measured count again.
    private val pinFileCeiling = 248

    /**
     * Text assertions in those files, frozen 2026-12-12. A text assertion is every `contains(` or
     * `containsMatchIn(` token not preceded by a letter, digit or underscore: the rule
     * tools/classify-source-pins.mjs applies (its header says what it catches and misses). The file
     * count alone let new assertions pile into the files that stayed. This ceiling, like the file
     * one, may only go DOWN: lower it in the change that converts a pin to a behaviour test, and
     * never raise it to make room for a new text assertion.
     */
    private val pinAssertionCeiling = 2511

    private val assertionToken = Regex("""(?<![A-Za-z0-9_])(?:contains|containsMatchIn)\(""")

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun testRoots(): List<File> = listOf(
        "app/src/test", "androidTest/app", "ai/src/test", "common/src/test", "search/src/test",
        "local-llm/src/test", "web/src/test", "document/src/test", "highlight/src/test",
        "material3/src/test", "speech/src/test", "videogen/src/test", "workspace/src/test",
        "oauth/src/test", "llama-cpp/src/test",
    ).map { File(repoRoot(), it) }.filter { it.isDirectory }

    /** Every test file that reads a file as text (this one aside), with its text. */
    private fun pinFiles(): List<Pair<File, String>> = testRoots()
        .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        .filter { it.name != "SourcePinBudgetTest.kt" }
        .map { file -> file to file.readText().replace("\r\n", "\n") }
        .filter { (_, text) -> text.contains("readText()") && text.contains("File(") }

    @Test
    fun `source-pin tests stay within the frozen budget`() {
        val pinFiles = pinFiles()
        assertTrue(
            "source-pin files grew to ${pinFiles.size} (ceiling $pinFileCeiling). " +
                "Pin only wiring that cannot run on the JVM; behavior claims become behavior tests.",
            pinFiles.size <= pinFileCeiling,
        )
    }

    @Test
    fun `text assertions in source-pin tests stay within the frozen budget`() {
        val perFile = pinFiles().map { (file, text) -> file.name to assertionToken.findAll(text).count() }
        val total = perFile.sumOf { it.second }
        assertTrue(
            "text assertions in source-pin files grew to $total (ceiling $pinAssertionCeiling); the most: " +
                "${perFile.sortedByDescending { it.second }.take(5)}. A new claim about behaviour is a behaviour test.",
            total <= pinAssertionCeiling,
        )
    }

    @Test
    fun `template test scaffolds are gone`() {
        val root = repoRoot()
        val scaffolds = root.walkTopDown()
            .filter { it.isFile && (it.name == "ExampleUnitTest.kt" || it.name == "ExampleInstrumentedTest.kt") }
            .filter { file ->
                val relative = file.relativeTo(root).path.replace('\\', '/')
                // The upstream llama.cpp submodule ships its own templates; not our code.
                !relative.contains("llama-cpp/native/llama.cpp/")
            }
            .map { it.relativeTo(root).path }
            .toList()
        assertTrue("template test scaffolds still present: $scaffolds", scaffolds.isEmpty())
        assertTrue(
            "the real workspace HTTP test keeps its explicit name",
            File(root, "workspace/src/test/java/me/rerere/workspace/WorkspaceHttpServerTest.kt").isFile,
        )
    }
}
