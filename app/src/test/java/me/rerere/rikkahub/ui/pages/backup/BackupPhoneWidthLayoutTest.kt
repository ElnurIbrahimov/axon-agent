package me.rerere.rikkahub.ui.pages.backup

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.ui.pages.backup.components.BackupItemsPicker
import me.rerere.rikkahub.ui.pages.backup.tabs.SnapshotListSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The backup page at the width of a phone card (about 347 dp): on a test phone the item
 * chips broke mid-word ("Worksp-ace files") and the snapshot rows squeezed the size and "Delete"
 * into one-letter columns.
 */
@RunWith(RobolectricTestRunner::class)
// Real text measurement: the default fake fonts are about 1 dp a letter.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class BackupPhoneWidthLayoutTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    private fun lineCount(text: String, substring: Boolean = false): Int {
        val node = compose.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
            .fetchSemanticsNodes().first()
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.first().lineCount
    }

    @Test
    fun `backup item chips keep each label whole at phone width`() {
        val labels = listOf(
            app.getString(R.string.backup_page_chat_records),
            app.getString(R.string.backup_page_files),
            app.getString(R.string.backup_page_workspace_files),
            app.getString(R.string.backup_page_credentials),
        )
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(347.dp)) {
                    BackupItemsPicker(
                        entries = WebDavConfig.BackupItem.entries,
                        selected = WebDavConfig.BackupItem.entries.take(3),
                        label = { labels[it.ordinal] },
                        showCredentialsWarning = false,
                        onCheckedChange = { _, _ -> },
                    )
                }
            }
        }
        labels.forEach { label -> assertEquals("'$label' lines", 1, lineCount(label)) }
        // Each chip is as wide as its words: equal segments gave "Workspace files" the same room
        // as "Files", which broke it mid-word on the phone.
        val files = compose.onNodeWithText(labels[1]).getBoundsInRoot().width
        val workspace = compose.onNodeWithText(labels[2]).getBoundsInRoot().width
        assertTrue("'${labels[2]}' is $workspace wide, '${labels[1]}' $files", workspace > files + 20.dp)
    }

    @Test
    fun `phone copies show what made them, when and how big, on one line each, with a menu`() {
        val dir = kotlin.io.path.createTempDirectory("snapshots").toFile()
        val weekly = File(dir, "auto_20261119_030000.zip").apply { writeBytes(ByteArray(4_928_000)) }
        val update = File(dir, "pre_upgrade_20261118_180546_v59.zip").apply { writeBytes(ByteArray(10)) }
        try {
            compose.setContent {
                MaterialTheme {
                    Box(Modifier.width(347.dp)) {
                        SnapshotListSection(
                            snapshots = listOf(weekly, update),
                            onRestore = {},
                            onDelete = {},
                            onBrowse = {},
                        )
                    }
                }
            }
            assertEquals("weekly title lines", 1, lineCount(app.getString(R.string.backup_copy_weekly)))
            assertEquals("update title lines", 1, lineCount(app.getString(R.string.backup_copy_before_update)))
            assertEquals("date and size lines", 1, lineCount(" · ", substring = true))
            // The raw file names are not shown; each row has its own menu.
            assertEquals(0, compose.onAllNodesWithText(weekly.name, useUnmergedTree = true).fetchSemanticsNodes().size)
            assertEquals(
                2,
                compose.onAllNodesWithContentDescription(app.getString(R.string.backup_copy_more)).fetchSemanticsNodes().size,
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
