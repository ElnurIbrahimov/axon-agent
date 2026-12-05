package me.rerere.rikkahub.ui.components.ui

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The kit parts behave like the stock ones they replace. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KitPartsTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the slim switch toggles and keeps a full-size touch target`() {
        compose.setContent {
            var on by remember { mutableStateOf(false) }
            MaterialTheme { Switch(checked = on, onCheckedChange = { on = it }) }
        }
        val switch = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))

        switch.assertIsOff().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        switch.performClick()
        switch.assertIsOn()
    }

    @Test
    fun `menu items, including a destructive one, take clicks`() {
        compose.setContent {
            var picked by remember { mutableStateOf("none") }
            MaterialTheme {
                Box {
                    Text("picked: $picked")
                    AppDropdownMenu(expanded = true, onDismissRequest = {}) {
                        AppMenuItem(text = { Text("Rename") }, onClick = { picked = "rename" })
                        AppMenuItem(text = { Text("Delete") }, onClick = { picked = "delete" }, destructive = true)
                    }
                }
            }
        }

        compose.onNodeWithText("Delete").performClick()

        compose.onNodeWithText("picked: delete").assertExists()
    }

    @Test
    fun `the sheet shows its content and the buttons take clicks`() {
        compose.setContent {
            var taps by remember { mutableIntStateOf(0) }
            MaterialTheme {
                AppBottomSheet(onDismissRequest = {}) {
                    Text("Sheet body")
                    AppSecondaryButton(onClick = { taps++ }) { Text("Secondary $taps") }
                    AppQuietButton(onClick = { taps++ }) { Text("Quiet") }
                    AppDangerButton(onClick = { taps++ }) { Text("Danger") }
                }
            }
        }

        compose.onNodeWithText("Sheet body").assertExists()
        compose.onNodeWithText("Quiet").performClick()
        compose.onNodeWithText("Danger").performClick()
        compose.onNodeWithText("Secondary 2").assertExists()
    }

    @Test
    fun `a sole quiet action takes the soft accent, a dismiss stays muted`() {
        val seen = mutableMapOf<String, Color>()
        var undos = 0
        compose.setContent {
            MaterialTheme {
                seen["muted"] = MaterialTheme.colorScheme.onSurfaceVariant
                seen["soft accent"] = MaterialTheme.appSurfaces.onAccentContainer
                Column {
                    AppQuietButton(onClick = {}) {
                        seen["dismiss"] = LocalContentColor.current
                        Text("Dismiss")
                    }
                    AppQuietButton(onClick = { undos++ }, accent = true) {
                        seen["undo"] = LocalContentColor.current
                        Text("Undo")
                    }
                }
            }
        }

        compose.onNodeWithText("Undo").performClick()

        assertEquals(1, undos)
        assertEquals(seen["soft accent"], seen["undo"])
        assertEquals(seen["muted"], seen["dismiss"])
    }

    @Test
    fun `a quiet action on a coloured card takes the colour it is given`() {
        val onCard = Color(0xFF5C1A12)
        var seen = Color.Unspecified
        compose.setContent {
            MaterialTheme {
                AppQuietButton(onClick = {}, contentColor = onCard) {
                    seen = LocalContentColor.current
                    Text("Dismiss")
                }
            }
        }

        compose.onNodeWithText("Dismiss").assertExists()
        assertEquals(onCard, seen)
    }

    @Test
    fun `the primary button takes clicks`() {
        var taps = 0
        compose.setContent { MaterialTheme { AppPrimaryButton(onClick = { taps++ }) { Text("Allow") } } }

        compose.onNodeWithText("Allow").performClick()
        assertEquals(1, taps)
    }

    @Test
    fun `the confirm dialog shows its title and both answers fire`() {
        val events = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                AppConfirmDialog(
                    show = true,
                    title = "Delete chat?",
                    confirmText = "Delete",
                    dismissText = "Keep",
                    onConfirm = { events += "confirm" },
                    onDismiss = { events += "dismiss" },
                    destructive = true,
                ) { Text("This cannot be undone.") }
            }
        }

        compose.onNodeWithText("Delete chat?").assertExists()
        compose.onNodeWithText("This cannot be undone.").assertExists()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Keep").performClick()
        assertEquals(listOf("confirm", "dismiss"), events)
    }

    @Test
    fun `the empty state shows one line and its optional action`() {
        var tapped = false
        compose.setContent {
            MaterialTheme {
                EmptyState(
                    icon = HugeIcons.WebDesign01,
                    text = "Nothing saved yet",
                    actionLabel = "Open a chat",
                    onAction = { tapped = true },
                )
            }
        }

        compose.onNodeWithText("Nothing saved yet").assertExists()
        compose.onNodeWithText("Open a chat").performClick()
        assertTrue(tapped)
    }

    @Test
    fun `a kit row puts its status under the title, keeps the chevron and takes a tap`() {
        var taps = 0
        compose.setContent {
            MaterialTheme {
                AppCardRow(
                    title = "Theme",
                    subtitle = "Pick the app colours",
                    icon = HugeIcons.WebDesign01,
                    status = "Paper & Clay",
                    onClick = { taps++ },
                )
            }
        }

        compose.onNodeWithText("Pick the app colours").assertDoesNotExist()
        val title = compose.onNodeWithText("Theme", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText("Paper & Clay", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("status sits under the title", status.top >= title.bottom)
        assertEquals(title.left, status.left, 0.5f)
        compose.onNodeWithText("Theme").performClick()
        assertEquals(1, taps)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun `a row icon is a plain 24dp outline with no tinted square behind it`() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.testTag("icon").background(Color.White)) { AppRowIcon(icon = HugeIcons.WebDesign01, tint = 3) }
            }
        }

        compose.onNodeWithTag("icon").assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
        val pixels = compose.onNodeWithTag("icon").captureToImage().toPixelMap()
        val background = (0 until pixels.width).sumOf { x -> (0 until pixels.height).count { y -> pixels[x, y] == Color.White } }
        val share = background.toFloat() / (pixels.width * pixels.height)
        assertTrue("an outline leaves most of its box unpainted, got $share", share > 0.5f)
    }

    // Native graphics measure text for real; the legacy stub makes every label ~35dp tall,
    // which would hold the tab above 48dp on its own and hide a too-small minimum.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun `segmented tabs select one tab at a time`() {
        compose.setContent {
            var tab by remember { mutableIntStateOf(0) }
            MaterialTheme {
                AppTabs(
                    tabs = listOf("Artifacts", "Favorites"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                    modifier = Modifier.testTag("tabs"),
                )
            }
        }
        val tabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        compose.onAllNodes(tabRole).assertCountEquals(2)
        // A 48dp track with 48dp touch targets: the tab spans the track, the pill sits inside it.
        compose.onNodeWithTag("tabs").assertHeightIsEqualTo(48.dp)
        for (label in listOf("Artifacts", "Favorites")) {
            val tab = compose.onNodeWithText(label).assert(tabRole).assertHeightIsAtLeast(48.dp)
            val touchHeight = with(compose.density) { tab.fetchSemanticsNode().touchBoundsInRoot.height.toDp() }
            assertTrue("$label touch target is $touchHeight", touchHeight >= 48.dp)
        }
        compose.onNodeWithText("Artifacts").assertIsSelected()
        compose.onNodeWithText("Favorites").performClick()
        compose.onNodeWithText("Favorites").assertIsSelected()
        compose.onNodeWithText("Artifacts").assertIsNotSelected()
    }
}
