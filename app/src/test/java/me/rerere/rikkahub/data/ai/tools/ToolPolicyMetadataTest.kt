package me.rerere.rikkahub.data.ai.tools

import java.io.File
import me.rerere.rikkahub.browser.BrowserToolDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.1 - exhaustiveness + default-deny invariants for
 * [TOOL_POLICY_CLASSES]. The table is no longer "data only": it drives the approval and
 * unattended gates, so these tests are the security contract:
 *
 *  - every tool construction in the tools sources must be classified (both ways);
 *  - a side-effecting class may only skip the interactive prompt via a reviewed
 *    exception, never by simply being new;
 *  - every name on the approval or unattended lists must carry a class.
 */
class ToolPolicyMetadataTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun scrapedToolNames(): Set<String> {
        val names = linkedSetOf<String>()
        val roots = listOf(
            "app/src/main/java/me/rerere/rikkahub/data/ai/tools",
            "app/src/main/java/me/rerere/rikkahub/subagent",
            "app/src/main/java/me/rerere/rikkahub/data/ai",
            "app/src/main/java/me/rerere/rikkahub/automation",
            "app/src/main/java/me/rerere/rikkahub/skills",
            "app/src/main/java/me/rerere/rikkahub/workflow/tools",
            // audit-2026-10-27 1.5 - the browser tools declare `name = BrowserToolDefaults.X`,
            // and the constants live here. Without this root the scrape saw none of them, so the
            // surface was understated by the whole browser family.
            "app/src/main/java/me/rerere/rikkahub/browser",
            // audit/2026-10-29 8.3 - the two tool families that lived outside every root, so
            // their names were never in the scrape and never had to be classified. That is how
            // check_app_updates and check_token_usage ended up failing closed (prompting on every
            // call) without a single red test.
            "app/src/main/java/me/rerere/rikkahub/reliability",
            "app/src/main/java/me/rerere/rikkahub/costguards",
            // audit/2026-10-29 room-3 - the room board tools are constructed next to the room
            // domain they belong to, not under data/ai/tools. A tool constructed outside this
            // scan is exactly what "classified but no longer constructed" reports, so the root
            // moves with the code rather than the code moving to fit the scan.
            "app/src/main/java/me/rerere/rikkahub/room",
        )
        val files = roots.flatMap { root ->
            File(repoRoot(), root).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        }
        val literal = Regex("name\\s*=\\s*\"([a-z][a-z0-9_]{2,40})\"")
        val constant = Regex("const\\s+val\\s+([A-Z_][A-Z0-9_]*)\\s*=\\s*\"([a-z][a-z0-9_]{2,40})\"")
        val constantRef = Regex("name\\s*=\\s*(?:([A-Za-z_][A-Za-z0-9_]*)\\.)?([A-Z_][A-Z0-9_]*)")
        // audit-2026-10-27 1.5b - resolve a `name = X.CONST` reference through the OWNER, not by
        // constant name alone. Keying only on `CONST` made `name = BrowserToolDefaults.DONE` also
        // collect `PlanAnnotationSupport.DONE` ("done"), a plan-status string that is not a tool.
        // A file's constants are attributed to the objects it declares, so the pair (owner, const)
        // is unique across the scanned roots.
        val qualified = mutableMapOf<String, String>()
        val perFile = files.associateWith { mutableMapOf<String, String>() }
        files.forEach { f ->
            val text = f.readText().replace("\r\n", "\n")
            val owners = Regex("(?:object|class|interface)\\s+([A-Za-z_][A-Za-z0-9_]*)")
                .findAll(text).map { it.groupValues[1] }.toSet()
            val consts = constant.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
            perFile.getValue(f).putAll(consts)
            owners.forEach { owner -> consts.forEach { (k, v) -> qualified["$owner.$k"] = v } }
        }
        files.forEach { f ->
            val text = f.readText().replace("\r\n", "\n")
            literal.findAll(text).forEach { names += it.groupValues[1] }
            constantRef.findAll(text).forEach { m ->
                val qualifier = m.groupValues[1]
                val constName = m.groupValues[2]
                val value = if (qualifier.isEmpty()) perFile[f]?.get(constName)
                else qualified["$qualifier.$constName"]
                value?.let { names += it }
            }
        }
        // `external_automation` and `browser_prefs` are DataStore file names declared with
        // `preferencesDataStore(name = ...)`, not tools.
        names -= NON_TOOL_SCRAPE_EXCEPTIONS
        return names
    }

    private companion object {
        val NON_TOOL_SCRAPE_EXCEPTIONS = setOf("external_automation", "browser_prefs")

        /** Tool names built dynamically (or outside the scanned roots): classified in the
         *  table, invisible to the scrape - excluded from the stale-row direction only. */
        val KNOWN_DYNAMIC_NAMES = setOf(
            "browser_click", "browser_type", "browser_scroll", "browser_submit",
            "browser_select", "browser_press_key", "browser_click_and_read",
            // Deferred-loading meta tool: constructed as `name = TOOL_SEARCH_NAME`.
            "tool_search",
            "generate_bug_report", "external_automation_remove_trusted_package",
        )
    }

    @Test
    fun `every constructed tool name is classified`() {
        val missing = scrapedToolNames() - TOOL_POLICY_CLASSES.keys
        assertTrue("unclassified tool names: $missing", missing.isEmpty())
    }

    @Test
    fun `no classified name is stale`() {
        val scraped = scrapedToolNames()
        val stale = TOOL_POLICY_CLASSES.keys - scraped - KNOWN_DYNAMIC_NAMES -
            BrowserToolDefaults.ALL_TOOLS
        assertTrue("classified but no longer constructed: $stale", stale.isEmpty())
    }

    @Test
    fun `every gated tool carries a policy class`() {
        val missing = ToolApprovalDefaults.UNATTENDED_FORBIDDEN - TOOL_POLICY_CLASSES.keys
        assertTrue("gated but unclassified: $missing", missing.isEmpty())
    }

    @Test
    fun `every approval-listed tool carries a policy class`() {
        val missing = (ToolApprovalDefaults.ALWAYS_ASK + ToolApprovalDefaults.NO_ALWAYS_ALLOW) -
            TOOL_POLICY_CLASSES.keys
        assertTrue("approval-listed but unclassified: $missing", missing.isEmpty())
    }

    @Test
    fun `classes cover every enum value`() {
        assertEquals(ToolPolicyClass.entries.toSet(), TOOL_POLICY_CLASSES.values.toSet())
    }

    @Test
    fun `no side-effecting class is auto-approved without a reviewed exception`() {
        // The inversion's whole point: a new WRITE/SPEND/PRIVILEGED tool is gated unless
        // someone deliberately added it to INTERACTIVE_AUTO_APPROVE (with a comment).
        val violations = TOOL_POLICY_CLASSES.filter { (name, policy) ->
            policy !in AUTO_APPROVED_POLICY_CLASSES &&
                name !in INTERACTIVE_AUTO_APPROVE &&
                !ToolApprovalDefaults.requiresApproval(name)
        }
        assertTrue(
            "side-effecting tools slipped through the default-deny gate: ${violations.keys}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `read classes are not accidentally gated`() {
        val gated = TOOL_POLICY_CLASSES.filter { (name, policy) ->
            policy in AUTO_APPROVED_POLICY_CLASSES &&
                name !in ToolApprovalDefaults.ALWAYS_ASK &&
                name !in ToolApprovalDefaults.NO_ALWAYS_ALLOW &&
                ToolApprovalDefaults.requiresApproval(name)
        }
        assertTrue("read-only tools require approval: ${gated.keys}", gated.isEmpty())
    }

    @Test
    fun `browser tool constants are all classified and classed correctly`() {        val missing = BrowserToolDefaults.ALL_TOOLS - TOOL_POLICY_CLASSES.keys
        assertTrue("unclassified browser tools: $missing", missing.isEmpty())
        BrowserToolDefaults.WRITE_TOOLS.forEach { name ->
            assertEquals("$name must be PRIVILEGED", ToolPolicyClass.PRIVILEGED, TOOL_POLICY_CLASSES[name])
        }
        BrowserToolDefaults.LOOP_CONTROL_TOOLS.forEach { name ->
            assertEquals("$name must be READ_ONLY", ToolPolicyClass.READ_ONLY, TOOL_POLICY_CLASSES[name])
        }
        // Reads are read classes; OPEN is the exception - its destination is the consent
        // moment (ALWAYS_ASK), so it is PRIVILEGED.
        (BrowserToolDefaults.READ_TOOLS - "browser_open").forEach { name ->
            assertTrue("$name must be a read class", TOOL_POLICY_CLASSES[name] in AUTO_APPROVED_POLICY_CLASSES)
        }
        assertEquals(ToolPolicyClass.PRIVILEGED, TOOL_POLICY_CLASSES["browser_open"])
    }

    @Test
    fun `deferred-loading meta tool stays frictionless`() {
        // Constructed via TOOL_SEARCH_NAME, so the literal scraper cannot see it; pinned
        // explicitly because the inversion would otherwise make deferred loading prompt.
        assertEquals(ToolPolicyClass.READ_ONLY, TOOL_POLICY_CLASSES[TOOL_SEARCH_NAME])
        assertTrue(!ToolApprovalDefaults.requiresApproval(TOOL_SEARCH_NAME))
        assertTrue(ToolApprovalDefaults.allowedUnattended(TOOL_SEARCH_NAME))
    }

    @Test
    fun `tool surface stays within budget and follows the naming scheme`() {
        // Audit 2026-10-18 P2.1.7 - growth is a reviewed decision, not a side effect.
        val names = scrapedToolNames()
        assertTrue(
            "tool surface grew to ${names.size} (budget ${ToolSurfaceBudget.MAX_REGISTERED_TOOLS}); " +
                "raise the budget deliberately or merge/drop tools",
            names.size <= ToolSurfaceBudget.MAX_REGISTERED_TOOLS,
        )
        names.forEach { name ->
            assertTrue(
                "'$name' violates the tool naming scheme",
                ToolSurfaceBudget.TOOL_NAME_PATTERN.matches(name),
            )
        }
        val doc = File(repoRoot(), "docs/references/tool-surface.md")
        assertTrue("tool-surface contract is documented", doc.isFile)
        val text = doc.readText().replace("\r\n", "\n")
        assertTrue("naming scheme documented", text.contains("## Naming scheme"))
        listOf("shell", "web_", "read_file").forEach {
            assertTrue("family disambiguation covers $it", text.contains(it))
        }
        assertTrue("budget mechanism documented", text.contains("ToolSurfaceBudget.MAX_REGISTERED_TOOLS"))
    }

    @Test
    fun `every classified tool has a line in tool-surface md`() {
        // AGENTS.md rule 5 (E14): a tool needs a policy class AND a tool-surface.md line. Only the
        // class was machine-checked, and 124+ tools had no line. A line names the tool in backticks.
        val doc = File(repoRoot(), "docs/references/tool-surface.md").readText()
        // Longer than the naming scheme's 41: external_automation_remove_trusted_package is 42 and classified.
        val named = Regex("`([a-z][a-z0-9_]{2,63})`").findAll(doc).map { it.groupValues[1] }.toSet()
        val missing = TOOL_POLICY_CLASSES.keys - named
        assertTrue(
            "tools with a policy class but no tool-surface.md line (add one, see its last section): ${missing.sorted()}",
            missing.isEmpty(),
        )
        // Its "one line each" table names each tool's class: that column says what the table here says.
        val classColumn = Regex("""\| `([a-z][a-z0-9_]{2,63})` \| ([A-Z_]+) \|""").findAll(doc)
            .associate { it.groupValues[1] to it.groupValues[2] }
        val disagree = classColumn.filter { (name, cls) -> TOOL_POLICY_CLASSES[name]?.name != cls }
        assertTrue("tool-surface.md's class column disagrees with ToolPolicyMetadata: $disagree", disagree.isEmpty())
    }
}
