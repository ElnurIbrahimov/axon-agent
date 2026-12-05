package me.rerere.rikkahub.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-Kotlin coverage for the workspace-tool prefix rules used to keep workspace_ tools
 * out of the global always-allow set (issue #44): [isWorkspaceToolName] guards every
 * write/read of that set, and [migrateUngrantableToolsFrom] backs the lazy one-shot
 * cleanup of stale entries.
 */
class ToolApprovalPreferencesWorkspaceFilterTest {

    // --- isWorkspaceToolName ----------------------------------------------------------

    @Test
    fun isWorkspaceToolName_workspacePrefixed_true() {
        assertTrue(isWorkspaceToolName("workspace_read_file"))
        assertTrue(isWorkspaceToolName("workspace_shell"))
        assertTrue(isWorkspaceToolName("workspace_"))
    }

    @Test
    fun isWorkspaceToolName_nonWorkspaceTool_false() {
        assertFalse(isWorkspaceToolName("launch_activity"))
        assertFalse(isWorkspaceToolName("read_file"))
        assertFalse(isWorkspaceToolName(""))
        // Must be a prefix match, not a substring match anywhere in the name.
        assertFalse(isWorkspaceToolName("my_workspace_tool"))
    }

    // --- migrateUngrantableToolsFrom ------------------------------------------------------

    @Test
    fun migrateUngrantableToolsFrom_noWorkspaceEntries_keepsEverythingRemovesNothing() {
        val stored = setOf("set_volume", "read_file", "get_battery_status")
        val (kept, removed) = migrateUngrantableToolsFrom(stored)
        assertEquals(stored, kept)
        assertTrue(removed.isEmpty())
    }

    @Test
    fun migrateUngrantableToolsFrom_mixedEntries_filtersAndReportsRemoved() {
        val stored = setOf("set_volume", "workspace_shell", "read_file", "workspace_write_file")
        val (kept, removed) = migrateUngrantableToolsFrom(stored)
        assertEquals(setOf("set_volume", "read_file"), kept)
        assertEquals(setOf("workspace_shell", "workspace_write_file"), removed)
    }

    @Test
    fun migrateUngrantableToolsFrom_allWorkspaceEntries_keepsEmptySet() {
        val stored = setOf("workspace_shell", "workspace_read_file")
        val (kept, removed) = migrateUngrantableToolsFrom(stored)
        assertTrue(kept.isEmpty())
        assertEquals(stored, removed)
    }

    @Test
    fun migrateUngrantableToolsFrom_shellTools_areRevoked() {
        // Shell tools are chat-scoped only: a permanent grant stored before that rule is dropped
        // on read and removed from disk, so it cannot keep auto-approving commands.
        val stored = setOf("termux_run_command", "shizuku_exec", "ssh_exec", "set_volume")
        val (kept, removed) = migrateUngrantableToolsFrom(stored)
        assertEquals(setOf("set_volume"), kept)
        assertEquals(setOf("termux_run_command", "shizuku_exec", "ssh_exec"), removed)
    }

    @Test
    fun migrateUngrantableToolsFrom_noPermanentGrantTools_areRevoked() {
        // A tool that never gets a permanent grant (NO_ALWAYS_ALLOW, an MCP relay) left by an old
        // client's Always no longer sits in the set, where Settings listed it as always allowed.
        val stored = setOf("web_fetch", "mcp__s__t", "set_volume")
        val (kept, removed) = migrateUngrantableToolsFrom(stored)
        assertEquals(setOf("set_volume"), kept)
        assertEquals(setOf("web_fetch", "mcp__s__t"), removed)
        assertFalse(isGrantableAlways("web_fetch"))
        assertTrue(isGrantableAlways("set_volume"))
    }

    @Test
    fun migrateUngrantableToolsFrom_emptySet_noop() {
        val (kept, removed) = migrateUngrantableToolsFrom(emptySet())
        assertTrue(kept.isEmpty())
        assertTrue(removed.isEmpty())
    }
}
