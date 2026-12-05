package me.rerere.rikkahub.ui.pages.backup.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The other chips keep their size when the credentials warning appears, and it sits below them. */
@RunWith(RobolectricTestRunner::class)
// Real text measurement: the default fake fonts are about 1 dp a letter.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class BackupItemsPickerTest {

    @get:Rule
    val compose = createComposeRule()

    private val chips = listOf("Chats", "Files", "Work", "Keys")

    @Test
    fun `ticking the credentials chip keeps the other chips their size and shows the warning below them`() {
        compose.setContent {
            MaterialTheme {
                var selected by remember { mutableStateOf(listOf("Chats", "Files")) }
                Box(Modifier.width(400.dp)) {
                    BackupItemsPicker(
                        entries = chips,
                        selected = selected,
                        label = { it },
                        showCredentialsWarning = "Keys" in selected,
                        onCheckedChange = { item, checked -> selected = if (checked) selected + item else selected - item },
                    )
                }
            }
        }
        val before = chips.associateWith { compose.onNodeWithText(it).getBoundsInRoot() }
        before.forEach { (chip, bounds) ->
            assertTrue("$chip is ${bounds.width} wide before", bounds.width >= 60.dp)
        }

        compose.onNodeWithText("Keys").performClick()

        val warning = RuntimeEnvironment.getApplication()
            .getString(R.string.backup_page_credentials_warning)
        val warningBounds = compose.onNodeWithText(warning).getBoundsInRoot()
        chips.forEach { chip ->
            val after = compose.onNodeWithText(chip).getBoundsInRoot()
            if (chip != "Keys") {
                assertEquals("$chip width", before.getValue(chip).width, after.width)
                assertEquals("$chip height", before.getValue(chip).height, after.height)
            }
            assertTrue("the warning sits below $chip", warningBounds.top >= after.bottom)
        }
    }
}
