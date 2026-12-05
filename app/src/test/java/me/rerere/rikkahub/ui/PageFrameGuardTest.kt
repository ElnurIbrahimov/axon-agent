package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Architecture rule (like ModuleBoundaryTest), not a behaviour pin: pages are built on the kit.
 * No file under ui/pages, ui/activity, workflow/ui, ui/components (outside the kit itself in
 * ui/components/ui) or browser may call Scaffold, a stock top app bar, a stock material3 Card
 * (plain, Outlined or Elevated), a bare TextButton, an OutlinedTextField, a stock SnackbarHost,
 * FilterChip, SegmentedButton or tab row; AppPage, AppCard, the kit buttons, AppTextField,
 * AppSnackbarHost, AppFilterChip, AppSegmentedButton and AppTabRow replace them.
 * ALLOWLIST names the files that still do, each with its reason, and may only shrink.
 */
class PageFrameGuardTest {

    private val sourceRoot = "app/src/main/java/me/rerere/rikkahub"
    private val guardedRoots = listOf("ui/pages", "ui/activity", "workflow/ui", "ui/components", "browser")

    /** The kit wraps the stock parts, so its own folder is the one place they are expected. */
    private val kitRoot = "ui/components/ui/"

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun offenders(): Map<String, Set<String>> {
        val base = File(repoRoot(), sourceRoot)
        guardedRoots.forEach { root ->
            assertTrue("guarded folder $root is gone - update guardedRoots", File(base, root).isDirectory)
        }
        return guardedRoots
            .flatMap { root -> File(base, root).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filterNot { it.relativeTo(base).invariantSeparatorsPath.startsWith(kitRoot) }
            .mapNotNull { file ->
                val parts = stockParts(file.readLines())
                if (parts.isEmpty()) null else file.relativeTo(base).invariantSeparatorsPath to parts
            }
            .toMap(sortedMapOf())
    }

    @Test
    fun `pages use AppPage and the kit`() {
        val unexpected = offenders().filterKeys { it !in ALLOWLIST }
        assertTrue(
            "stock page parts outside the allowlist - use AppPage, AppCard, AppQuietButton:\n" +
                unexpected.entries.joinToString("\n") { "${it.key}: ${it.value}" },
            unexpected.isEmpty(),
        )
    }

    @Test
    fun `the allowlist only names files that still need it`() {
        val stale = ALLOWLIST.keys - offenders().keys
        assertTrue("these are on the kit now - delete them from ALLOWLIST: $stale", stale.isEmpty())
    }

    @Test
    fun `the detector sees each stock part and ignores comments and the kit`() {
        assertEquals(setOf("Scaffold"), stockParts(listOf("    Scaffold(")))
        assertEquals(setOf("Scaffold"), stockParts(listOf("        Scaffold { innerPadding ->")))
        assertEquals(setOf("TopAppBar"), stockParts(listOf("LargeTopAppBar(title = {})")))
        assertEquals(setOf("TextButton"), stockParts(listOf("TextButton(onClick = {}) {")))
        assertEquals(setOf("OutlinedTextField"), stockParts(listOf("    OutlinedTextField(")))
        assertEquals(setOf("SnackbarHost"), stockParts(listOf("snackbarHost = { SnackbarHost(state) },")))
        assertEquals(setOf("FilterChip"), stockParts(listOf("        FilterChip(")))
        assertEquals(setOf("SegmentedButton"), stockParts(listOf("    SegmentedButton(")))
        assertEquals(setOf("TabRow"), stockParts(listOf("SecondaryScrollableTabRow(selectedTabIndex = 0) {")))
        assertEquals(
            emptySet<String>(),
            stockParts(listOf("AppFilterChip(", "AppSegmentedButton(", "AppTabRow(selectedTabIndex = 1) {", "SegmentedButtonDefaults.itemShape(0, 2)")),
        )
        assertEquals(
            emptySet<String>(),
            stockParts(listOf("    AppTextField(", "{ AppSnackbarHost(state) }", "OutlinedTextFieldDefaults.colors()")),
        )
        assertEquals(setOf("Card"), stockParts(listOf("androidx.compose.material3.Card(")))
        assertEquals(
            setOf("Card"),
            stockParts(listOf("import androidx.compose.material3.Card", "    Card(onClick = onOpen) {")),
        )
        assertEquals(
            setOf("Card"),
            stockParts(listOf("import androidx.compose.material3.OutlinedCard", "    OutlinedCard(")),
        )
        assertEquals(
            setOf("Card"),
            stockParts(listOf("import androidx.compose.material3.ElevatedCard", "    ElevatedCard(")),
        )
        assertEquals(setOf("Card"), stockParts(listOf("androidx.compose.material3.OutlinedCard(")))
        assertEquals(setOf("Card"), stockParts(listOf("import androidx.compose.material3.Card", "    Card {")))
        assertEquals(
            setOf("Card"),
            stockParts(listOf("import androidx.compose.material3.OutlinedCard", "        OutlinedCard {")),
        )
        assertEquals(setOf("Card"), stockParts(listOf("androidx.compose.material3.Card {")))
        assertEquals(emptySet<String>(), stockParts(listOf("    Card(onClick = onOpen) {")))
        assertEquals(emptySet<String>(), stockParts(listOf("    Card {")))
        assertEquals(emptySet<String>(), stockParts(listOf("import androidx.compose.material3.Card", "    AppCard {")))
        assertEquals(
            emptySet<String>(),
            stockParts(listOf("import androidx.compose.material3.Card", "    OutlinedCard(")),
        )
        assertEquals(
            emptySet<String>(),
            stockParts(
                listOf(
                    "import androidx.compose.material3.Card", "import androidx.compose.material3.OutlinedCard",
                    "colors = CardDefaults.cardColors(),", "TopAppBarDefaults.pinnedScrollBehavior()",
                    "AppQuietButton(onClick = {}) {",
                )
            ),
        )
        assertEquals(
            emptySet<String>(),
            stockParts(
                listOf(
                    "// Scaffold( in a comment", " * TextButton( in KDoc", "AppPage(title = t)",
                    "AppCard(onClick = {})", "ErrorCard(", "BottomSheetScaffold(", "return@Scaffold",
                )
            ),
        )
    }

    @Test
    fun `the allowlist is down to its justified entries`() {
        assertEquals(
            setOf(
                "ui/pages/chat/ChatPage.kt", "ui/activity/SafeModeActivity.kt", "ui/pages/chat/Export.kt",
                "browser/BrowserView.kt", "browser/BrowserAddressBar.kt",
            ),
            ALLOWLIST.keys,
        )
        ALLOWLIST.values.forEach { reason -> assertTrue("a reason, not a task number: $reason", reason.length > 40) }
    }

    @Test
    fun `the old CardGroup name is gone`() {
        val base = File(repoRoot(), sourceRoot)
        val callers = base.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readLines().any { OLD_CARD_GROUP.containsMatchIn(it) } }
            .map { it.relativeTo(base).invariantSeparatorsPath }
            .toList()
        assertTrue("still calling the old name: $callers", callers.isEmpty())
    }

    private fun stockParts(lines: List<String>): Set<String> {
        val code = lines.filterNot { line ->
            val t = line.trimStart()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        val importedCards = code.mapNotNull { STOCK_CARD_IMPORT.matchEntire(it.trim())?.groupValues?.get(1) }.toSet()
        val found = linkedSetOf<String>()
        code.filterNot { it.trimStart().startsWith("import ") }.forEach { line ->
            if (SCAFFOLD.containsMatchIn(line)) found += "Scaffold"
            if (TOP_APP_BAR.containsMatchIn(line)) found += "TopAppBar"
            if (TEXT_BUTTON.containsMatchIn(line)) found += "TextButton"
            if (OUTLINED_TEXT_FIELD.containsMatchIn(line)) found += "OutlinedTextField"
            if (SNACKBAR_HOST.containsMatchIn(line)) found += "SnackbarHost"
            if (FILTER_CHIP.containsMatchIn(line)) found += "FilterChip"
            if (SEGMENTED_BUTTON.containsMatchIn(line)) found += "SegmentedButton"
            if (STOCK_TAB_ROW.containsMatchIn(line)) found += "TabRow"
            if (QUALIFIED_CARD.containsMatchIn(line) ||
                BARE_CARD.findAll(line).any { it.groupValues[1] in importedCards }
            ) {
                found += "Card"
            }
        }
        return found
    }

    private companion object {
        val SCAFFOLD = Regex("""\bScaffold\s*[({]""")
        val TOP_APP_BAR = Regex("""\b(?:TopAppBar|LargeTopAppBar|MediumTopAppBar|CenterAlignedTopAppBar)\s*\(""")
        val TEXT_BUTTON = Regex("""\bTextButton\s*\(""")
        val OUTLINED_TEXT_FIELD = Regex("""(?<![\w.])OutlinedTextField\s*\(""")
        val SNACKBAR_HOST = Regex("""(?<![\w.])SnackbarHost\s*\(""")
        val FILTER_CHIP = Regex("""(?<![\w.])FilterChip\s*\(""")
        val SEGMENTED_BUTTON = Regex("""(?<![\w.])SegmentedButton\s*\(""")
        val STOCK_TAB_ROW = Regex("""(?<![\w.])(?:Primary|Secondary)(?:Scrollable)?TabRow\s*\(""")
        val STOCK_CARD_IMPORT = Regex("""import androidx\.compose\.material3\.((?:Outlined|Elevated)?Card)""")
        val QUALIFIED_CARD = Regex("""material3\.(?:Outlined|Elevated)?Card\s*[({]""")
        val BARE_CARD = Regex("""(?<![\w.])((?:Outlined|Elevated)?Card)\s*[({]""")
        val OLD_CARD_GROUP = Regex("""(?<![\w.])CardGroup\s*[({]""")

        /** Files still on stock parts, relative to app/src/main/java/me/rerere/rikkahub, with the reason. */
        val ALLOWLIST: Map<String, String> = mapOf(
            "ui/activity/SafeModeActivity.kt" to "the crash-recovery screen must not depend on the kit it may be recovering from; it inherits the tokens (spec section 6)",
            "ui/pages/chat/ChatPage.kt" to "the chat keeps its own header (spec section 2); it uses the same tokens",
            "ui/pages/chat/Export.kt" to "only ExportedChatMessage's cards are stock: they are drawn into the exported bitmap, not page chrome, and inherit the tokens (spec section 6)",
            "browser/BrowserView.kt" to "the in-app browser frames a WebView edge to edge between its address bar and AI stripe; AppPage's collapsing title has no place for an address field",
            "browser/BrowserAddressBar.kt" to "the browser's top bar is its editable address field with back, forward and refresh, not a page title; it uses the same tokens",
        )
    }

    /**
     * R9.3: a flow built inside composition (`repo.query(id).collectAsState(...)`) is a new
     * subscription - a new database query - on every recomposition, which on the chat screen is
     * every streamed chunk. Build it in `remember(keys) { ... }` (or a view model). The names
     * below return a cached StateFlow, so collecting them inline costs nothing.
     */
    @Test
    fun `no flow is built inline where it is collected`() {
        val stateFlowGetters = listOf("getConversationFlow(", "recentActionsFlow(", "taskActiveFlow(")
        val inline = Regex("""\)\.collectAsState(WithLifecycle)?\(""")
        val offenders = File(repoRoot(), sourceRoot).walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { (_, line) -> inline.containsMatchIn(line) && "remember" !in line && stateFlowGetters.none { it in line } }
                    .map { (i, line) -> "${file.name}:${i + 1}: ${line.trim()}" }
            }
            .toList()
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }
}
