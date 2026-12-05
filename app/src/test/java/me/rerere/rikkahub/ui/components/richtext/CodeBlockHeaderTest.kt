package me.rerere.rikkahub.ui.components.richtext

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * A code block's header is a label, not a toolbar: the language as written, one worded Copy that
 * ticks to Copied, and the rest behind one overflow. Every target is at least 48dp.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CodeBlockHeaderTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun startDependencies() {
        // The block looks up saved pages in the gallery; nothing here is read or written.
        val noArtifacts = Proxy.newProxyInstance(ArtifactDAO::class.java.classLoader, arrayOf(ArtifactDAO::class.java)) { _, _, _ ->
            null
        } as ArtifactDAO
        startKoin { modules(module { single { ArtifactRepository(noArtifacts) } }) }
    }

    @After
    fun stopDependencies() {
        stopKoin()
    }

    private fun show() {
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings.dummy(),
                LocalNavController provides Navigator(mutableListOf()),
            ) {
                MaterialTheme {
                    HighlightCodeBlock(code = "fun main() {\n    println(\"hi\")\n}", language = "kotlin")
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `the header names the language as written and copies in words`() {
        show()
        compose.onNodeWithText("kotlin").assertExists()
        compose.onNodeWithText("KOTLIN").assertDoesNotExist()
        compose.onNodeWithText("Copy").performClick()
        compose.onNodeWithText("Copied").assertExists()
    }

    @Test
    fun `copy and the overflow are 48dp targets`() {
        show()
        val minPx = with(compose.density) { 48.dp.toPx() } - 1f
        val copy = compose.onNodeWithText("Copy").fetchSemanticsNode().touchBoundsInRoot
        assertTrue("copy is $copy", copy.height >= minPx && copy.width >= minPx)
        val moreNode = compose.onNodeWithContentDescription("More options").fetchSemanticsNode()
        val more = moreNode.touchBoundsInRoot
        assertTrue("overflow is $more", more.height >= minPx && more.width >= minPx)
        assertTrue(moreNode.config.contains(SemanticsActions.OnClick))
    }

    @Test
    fun `save and full screen wait behind the overflow`() {
        show()
        compose.onNodeWithText("Save as file").assertDoesNotExist()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save as file").assertExists()
        compose.onNodeWithText("Open full screen").assertExists()
    }
}
