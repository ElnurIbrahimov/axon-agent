package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every page gets the same frame: a title, a working back arrow, actions and a 16dp margin. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppPageTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `shows the title, actions and content, and back pops the stack`() {
        val backStack = mutableListOf<NavKey>(Screen.Setting, Screen.SettingAbout)
        var acted = false
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(backStack)) {
                MaterialTheme {
                    AppPage(
                        title = "About",
                        actions = { IconButton(onClick = { acted = true }) { Text("act") } },
                    ) { padding -> Text("body", Modifier.padding(padding)) }
                }
            }
        }

        compose.onAllNodesWithText("About").onFirst().assertExists()
        compose.onNodeWithText("body").assertExists()
        compose.onNodeWithText("act").performClick()
        assertTrue(acted)
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf<NavKey>(Screen.Setting), backStack)
    }

    @Test
    fun `the content padding carries the 16dp page margin`() {
        var start: Dp = 0.dp
        var end: Dp = 0.dp
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    AppPage(title = "Page") { padding ->
                        val direction = LocalLayoutDirection.current
                        start = padding.calculateStartPadding(direction)
                        end = padding.calculateEndPadding(direction)
                        Text("body")
                    }
                }
            }
        }
        compose.waitForIdle()

        assertEquals(16.dp, start)
        assertEquals(16.dp, end)
    }

    @Test
    fun `a page that still pads for the keyboard gets no second gap`() {
        lateinit var view: View
        var keyboard: Dp = 0.dp
        var bottom: Dp = (-1).dp
        var fullHeight = -1
        var imePaddedHeight = -1
        compose.setContent {
            view = LocalView.current
            keyboard = with(LocalDensity.current) { KEYBOARD_PX.toDp() }
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    AppPage(title = "Page") { padding ->
                        bottom = padding.calculateBottomPadding()
                        Box(Modifier.fillMaxSize().onSizeChanged { fullHeight = it.height })
                        Box(Modifier.fillMaxSize().imePadding().onSizeChanged { imePaddedHeight = it.height })
                    }
                }
            }
        }
        compose.runOnIdle { showKeyboard(view, KEYBOARD_PX) }
        compose.waitForIdle()

        // AppPage's padding holds the keyboard, so a leftover imePadding() adds nothing.
        assertEquals(keyboard, bottom)
        assertTrue("content never measured", fullHeight > KEYBOARD_PX)
        assertEquals(fullHeight, imePaddedHeight)
    }

    @Test
    fun `the page body does not recompose when the keyboard moves`() {
        lateinit var view: View
        var bodyCompositions = 0
        var bottomPx = -1
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    AppPage(title = "Page") { padding ->
                        SideEffect { bodyCompositions++ }
                        Box(
                            Modifier.fillMaxSize().layout { measurable, constraints ->
                                bottomPx = padding.calculateBottomPadding().roundToPx()
                                val placeable = measurable.measure(constraints)
                                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("the body composed again on the first frame", 1, bodyCompositions)

        compose.runOnIdle { showKeyboard(view, KEYBOARD_PX) }
        compose.waitForIdle()

        assertEquals("the keyboard never reached the padding", KEYBOARD_PX, bottomPx)
        assertEquals("the keyboard recomposed the body", 1, bodyCompositions)
    }

    @Test
    fun `the page body does not recompose while the title collapses`() {
        var bodyCompositions = 0
        var topPx = -1
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(mutableListOf(Screen.Setting))) {
                MaterialTheme {
                    AppPage(title = "Page") { padding ->
                        SideEffect { bodyCompositions++ }
                        LazyColumn(
                            Modifier.fillMaxSize().testTag("list").layout { measurable, constraints ->
                                topPx = padding.calculateTopPadding().roundToPx()
                                val placeable = measurable.measure(constraints)
                                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                            },
                            contentPadding = padding,
                        ) {
                            items(100) { Text("row $it", Modifier.height(48.dp)) }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val expandedTop = topPx

        compose.onNodeWithTag("list").performTouchInput { swipeUp() }
        compose.waitForIdle()

        assertTrue("the title never collapsed ($expandedTop -> $topPx)", topPx < expandedTop)
        assertEquals("the collapse recomposed the body", 1, bodyCompositions)
    }

    @Test
    fun `a screen outside the navigator can drop the back arrow`() {
        compose.setContent {
            MaterialTheme {
                AppPage(title = "Safe mode", navigationIcon = {}) { Text("body") }
            }
        }

        compose.onNodeWithText("body").assertExists()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
    }

    @Test
    fun `a compact page keeps its title and back arrow`() {
        val backStack = mutableListOf<NavKey>(Screen.Setting, Screen.Workspaces)
        compose.setContent {
            CompositionLocalProvider(LocalNavController provides Navigator(backStack)) {
                MaterialTheme { AppPage(title = "Terminal", compact = true) { Text("shell") } }
            }
        }

        compose.onNodeWithText("Terminal").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf<NavKey>(Screen.Setting), backStack)
    }

    private fun showKeyboard(view: View, heightPx: Int) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, heightPx))
            .setVisible(WindowInsetsCompat.Type.ime(), true)
            .build()
        ViewCompat.dispatchApplyWindowInsets(view, insets)
    }

    private companion object {
        const val KEYBOARD_PX = 300
    }
}
