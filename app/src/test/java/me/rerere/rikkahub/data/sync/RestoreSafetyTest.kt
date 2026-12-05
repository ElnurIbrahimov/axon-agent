package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M51 - restore safety: preview/confirm on all three restore paths. */
class RestoreSafetyTest {

    @Test
    fun `all three restore paths confirm with a preview or notice`() {
        val import = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt")
        // Picker path parks behind the preview dialog.
        assertTrue(import.contains("pendingLocalRestore"))
        assertTrue(import.contains("pendingLocalPreview"))
        assertTrue(import.contains("RestorePreviewLines(preview)"))

        // Remote tabs: confirm before restore and before an unrecoverable delete.
        for (tab in listOf("WebDavTab.kt", "S3Tab.kt")) {
            val src = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/$tab")
            assertTrue("$tab restore confirm", src.contains("backup_restore_confirm_title"))
            assertTrue("$tab delete confirm", src.contains("backup_delete_confirm_title"))
            assertTrue("$tab pending states", src.contains("pendingRestoreItem") && src.contains("pendingDeleteItem"))
        }

        // Cross-device credential notice rides the restore confirm.
        val strings = SourcePin.text("app/src/main/res/values/strings.xml")
        assertTrue(strings.contains("backup_restore_credentials_notice"))
        assertTrue(strings.contains("backup_restore_confirm_body"))
    }
}
