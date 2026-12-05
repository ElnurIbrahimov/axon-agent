package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** U8g - each chip names a section and jumps to it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SectionJumpChipsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a tap jumps to that section`() {
        val jumps = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                SectionJumpChips(
                    sections = listOf(
                        "files" to R.string.assistant_page_local_tools_section_files,
                        "network" to R.string.assistant_page_local_tools_section_network,
                    ),
                    onJump = { jumps += it },
                )
            }
        }
        val app = RuntimeEnvironment.getApplication()
        compose.onNodeWithText(app.getString(R.string.assistant_page_local_tools_section_network)).performClick()
        compose.onNodeWithText(app.getString(R.string.assistant_page_local_tools_section_files)).performClick()
        assertEquals(listOf("network", "files"), jumps)
    }
}
