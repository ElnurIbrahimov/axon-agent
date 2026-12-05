package me.rerere.rikkahub.ui.pages.translator

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The translator's kit bottom bar: Translate is the primary button, Cancel while it runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TranslatorBottomBarTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `translate starts a translation and cancel stops it`() {
        val events = mutableListOf<String>()
        var translating by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                TranslatorBottomBar(
                    targetLanguage = Locale.ENGLISH,
                    onLanguageSelected = {},
                    translating = translating,
                    onTranslate = { events += "translate" },
                    onCancelTranslation = { events += "cancel" },
                )
            }
        }

        compose.onNodeWithText("Translate").performClick()
        translating = true
        compose.onNodeWithText("Translate").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()

        assertEquals(listOf("translate", "cancel"), events)
    }

    @Test
    fun `the empty result reads as body text, not a heading`() {
        compose.setContent { MaterialTheme { TranslationResult(translatedText = "") } }

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Translation result will be shown here").fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)

        assertEquals(Typography().bodyLarge.fontSize, layouts.single().layoutInput.style.fontSize)
    }
}
