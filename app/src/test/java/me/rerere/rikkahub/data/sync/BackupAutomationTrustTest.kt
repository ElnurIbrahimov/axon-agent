package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The external_automation store holds the on/off switch and the list of apps trusted to drive the
 * assistant through intents. Restoring it from an archive - a crafted one included - could switch
 * the feature on and trust another app. Trust is granted on the device, never restored.
 */
class BackupAutomationTrustTest {

    @Test
    fun `the external automation trust list is neither archived nor restored`() {
        assertFalse("external_automation" in BACKED_UP_STORE_FILES)
        assertFalse(isRestorablePreferenceStore("datastore/external_automation.preferences_pb"))
    }

    @Test
    fun `an archive pulled from webdav or s3 brings no credentials or trust lists`() {
        // Cloud archives are not authenticated: a planted one used to install a stranger's
        // Telegram bot token + whitelist (remote control of the agent) or approval grants.
        for (entry in listOf(
            "secrets.json",
            "datastore/telegram_bot.preferences_pb",
            "datastore/tool_approval.preferences_pb",
            "datastore/video_gen.preferences_pb",
            me.rerere.rikkahub.data.sync.PortableCredentials.TELEGRAM_ENTRY,
            me.rerere.rikkahub.data.sync.PortableCredentials.SSH_ENTRY,
        )) {
            assertTrue(entry, untrustedArchiveDrops(entry))
        }
        // Everything else in a cloud backup still restores.
        for (entry in listOf("settings.json", "datastore/browser_prefs.preferences_pb", "database/rikka_hub.db")) {
            assertFalse(entry, untrustedArchiveDrops(entry))
        }
    }

    @Test
    fun `an untrusted cloud archive installs no skills or agent-home files`() {
        // Skills and the agent home are read into the assistant's prompt: a planted archive
        // could leave a lasting prompt injection there.
        for (entry in listOf("skills/notes/SKILL.md", "workspace/AGENTS.md")) {
            assertTrue(entry, untrustedArchiveDrops(entry))
        }
        for (entry in listOf("upload/a.png", "workspaces/root/files/a.txt")) {
            assertFalse(entry, untrustedArchiveDrops(entry))
        }
    }

    @Test
    fun `ordinary config stores still restore`() {
        assertTrue(isRestorablePreferenceStore("datastore/browser_prefs.preferences_pb"))
    }
}
