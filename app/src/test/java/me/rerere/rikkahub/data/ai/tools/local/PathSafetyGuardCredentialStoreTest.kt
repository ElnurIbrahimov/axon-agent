package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4.1 pins: own-sandbox credential stores are off-limits to the file tools. These are
 * pure string-level pins, so they run on every host — the canonical-path integration tests
 * in FileManagerToolTest are Linux-only (Windows canonical paths never match /data/data).
 */
class PathSafetyGuardCredentialStoreTest {

    @Test
    fun `datastore preferences file is denied`() {
        assertTrue(
            PathSafetyGuard.isDeniedSandboxRelativePath("files/datastore/settings.preferences_pb")
        )
    }

    @Test
    fun `datastore segment is denied regardless of position or case`() {
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("DataStore/x"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/sub/datastore/y"))
    }

    @Test
    fun `shared prefs databases and no backup are denied`() {
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("shared_prefs/skill_secrets.xml"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("databases/rikkahub.db"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("no_backup/settings.preferences_pb"))
    }

    @Test
    fun `any preferences_pb leaf is denied even outside the datastore dir`() {
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/export/settings.preferences_pb"))
    }

    @Test
    fun `backslash separated paths are denied too`() {
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files\\datastore\\settings.preferences_pb"))
    }

    @Test
    fun `backup archives are denied by segment`() {
        // Security round: the auto-snapshot zips carry a full Room-DB copy (SSH secrets).
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/backups/auto/auto_2026-09-30.zip"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("Backups/auto/x.zip"))
        // the new (no_backup) location is covered by its own segment
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("no_backup/backups/auto/x.zip"))
    }

    @Test
    fun `the real WebView store is denied`() {
        // The app never sets a WebView data-directory suffix, so cookies and localStorage live
        // in app_webview/, not in the browser-profile folder the list used to name.
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("app_webview/Default/Cookies"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("app_webview/Default/Local Storage/leveldb/000003.log"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("app_webview_profile/Default/Cookies"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("cache/WebView/Default/HTTP Cache/index"))
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath("files/workspace/webview_notes.md"))
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath("cache/photos/IMG_1.jpg"))
    }

    @Test
    fun `workspace and user files stay allowed`() {
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath("files/workspace/notes.md"))
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath("files/datastore_notes.txt"))
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath("files/user_files/app.db"))
        assertFalse(PathSafetyGuard.isDeniedSandboxRelativePath(""))
    }

    @Test
    fun `deep-10 additions are denied`() {
        // 07-F4 / 08-F2: web auth salt + browser profile (cookies) + SSH trust + telemetry.
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/web_auth_salt"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/browser-profile/Default/Cookies"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/known_hosts"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/mcp/telemetry.json"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/cost/budget_alerts.json"))
        assertTrue(PathSafetyGuard.isDeniedSandboxRelativePath("files/model_metadata.json"))
    }
}
