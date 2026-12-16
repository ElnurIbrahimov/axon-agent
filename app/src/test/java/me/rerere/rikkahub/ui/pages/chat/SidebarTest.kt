package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.flowOf
import kotlin.uuid.Uuid
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.testsupport.drainAndroidUiDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Claude-style sidebar: the assistant on top, chat search with "Search everything" inside it, five
 * rows (Today, Runs, Library, Me, More), More reaching every page that left the
 * sidebar, one Recents section (Pinned above it only while a chat is pinned), and the profile
 * with a big "New chat" pill at the bottom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SidebarTest {

    @get:Rule
    val compose = createComposeRule()

    private val chat = Screen.Chat("c")

    private class Recorder : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            types += hapticFeedbackType
        }
    }

    private fun conversation(title: String, pinned: Boolean = false) =
        Conversation(assistantId = Uuid.random(), title = title, messageNodes = emptyList(), isPinned = pinned)

    /** What insertSeparators does: a separator before the first item and between every pair. */
    private fun withHeaders(chats: List<Conversation>): List<ConversationListItem> {
        val items = chats.map { ConversationListItem.Item(it) }
        return (listOf(null) + items).zip(items + listOf(null)).flatMap { (before, after) ->
            listOfNotNull(sectionSeparator(before, after), after)
        }
    }

    @Test
    fun `the rows open runs, library, me and the more sheet`() {
        val backStack = mutableListOf<NavKey>(chat)
        var moreOpened = false
        compose.setContent { MaterialTheme { SidebarNavRows(navController = Navigator(backStack), onMore = { moreOpened = true }) } }

        // Phase H: one Runs row (research is its Research chip) replaces Research and Agent activity.
        // Me opens the personal pages' tabs, on Commitments.
        listOf("Runs", "Library", "Me").forEach { compose.onNodeWithText(it).performClick() }
        compose.onNodeWithText("More").performClick()

        assertEquals(listOf(chat, Screen.SettingAgentActivity, Screen.Library(), Screen.Me()), backStack)
        assertTrue(moreOpened)
    }

    @Test
    fun `more reaches every page that left the sidebar`() {
        val backStack = mutableListOf<NavKey>(chat)
        var picked = 0
        compose.setContent { MaterialTheme { SidebarMoreList(navController = Navigator(backStack), onPicked = { picked++ }) } }

        // Phase H: History and Timeline live on the Activity page now.
        listOf("Stats", "Images", "Assistants")
            .forEach { compose.onNodeWithText(it).performClick() }

        assertEquals(listOf(chat, Screen.Stats, Screen.ImageGen, Screen.Assistant), backStack)
        assertEquals(3, picked)
        // The Translator page is gone, and People and Ideas are tabs of the Me page: More offers none.
        listOf("Translate", "People", "Ideas").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    // The phone's 384dp width; the sheet's first height would stop above the last entries.
    @Config(qualifiers = "w384dp-h800dp")
    @Test
    fun `the more sheet opens fully expanded, so every entry shows at once`() {
        compose.setContent { MaterialTheme { SidebarMoreSheet(navController = Navigator(mutableListOf(chat)), onDismiss = {}) } }

        listOf("Stats", "Images", "Assistants").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }

    @Test
    fun `every row is a full-size tap target`() {
        compose.setContent { MaterialTheme { SidebarNavRows(navController = Navigator(mutableListOf(chat)), onMore = {}) } }

        listOf("Today", "Runs", "Library", "Me", "More").forEach {
            compose.onNodeWithText(it).assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun `search filters chats and links to search everything`() {
        val queries = mutableListOf<String>()
        var everything = false
        compose.setContent {
            MaterialTheme {
                SidebarSearch(query = "", onQueryChange = { queries += it }, onSearchEverything = { everything = true })
            }
        }

        compose.onNodeWithText("Search chats").assertExists()
        // "Search everything" sits inside the field, at its end: no second row of search under it.
        compose.onNodeWithText("Search everything").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search everything").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("brief")

        assertEquals(listOf("brief"), queries)
        assertTrue(everything)
    }

    @Test
    fun `the keyboard's search key opens search everything`() {
        var everything = 0
        compose.setContent {
            MaterialTheme { SidebarSearch(query = "dentist", onQueryChange = {}, onSearchEverything = { everything++ }) }
        }

        compose.onNodeWithContentDescription("Search everything for “dentist”").assertExists()
        compose.onNode(hasSetTextAction()).performImeAction()

        assertEquals(1, everything)
    }

    @Test
    fun `people have their own icon, and more can start the first room`() {
        // The brain glyph means Memory (and Models); Me, home of the People tab, gets a face.
        assertTrue((sidebarRows + sidebarMoreDestinations).none { it.icon == HugeIcons.Brain02 })
        var rooms = 0
        var picked = 0
        compose.setContent {
            MaterialTheme {
                SidebarMoreList(navController = Navigator(mutableListOf(chat)), onPicked = { picked++ }, onNewRoom = { rooms++ })
            }
        }

        compose.onNodeWithText("New crew chat").performClick()

        assertEquals(1, rooms)
        assertEquals(1, picked)
    }

    @Test
    fun `the header names the assistant and opens the picker, with no new button up top`() {
        var picked = 0
        compose.setContent { MaterialTheme { SidebarHeader(assistantName = "Rikka", onPickAssistant = { picked++ }) } }

        // A screen reader announces what tapping the name does.
        compose.onNodeWithText("Rikka")
            .assert(
                SemanticsMatcher("tap labelled Switch assistant") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Switch assistant"
                }
            )
            .performClick()

        assertEquals(1, picked)
        compose.onNodeWithText("New chat").assertDoesNotExist()
    }

    @Test
    fun `the bottom bar edits the nickname, opens settings and starts a new chat with a confirm tick`() {
        val events = mutableListOf<String>()
        val recorder = Recorder()
        compose.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides recorder) {
                MaterialTheme {
                    SidebarBottomBar(
                        nickname = "Sam",
                        avatar = { Box(Modifier.size(36.dp)) },
                        onEditNickname = { events += "edit" },
                        onOpenSettings = { events += "settings" },
                        onNewChat = { events += "new" },
                    )
                }
            }
        }

        compose.onNodeWithText("Sam")
            .assert(
                SemanticsMatcher("tap labelled Edit nickname") {
                    it.config.getOrNull(SemanticsActions.OnClick)?.label == "Edit nickname"
                }
            )
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        val pill = compose.onNode(hasText("New chat") and hasClickAction())
        pill.assertHeightIsEqualTo(48.dp)
        pill.performClick()

        assertEquals(listOf("edit", "settings", "new"), events)
        compose.runOnIdle { assertEquals(listOf(HapticFeedbackType.Confirm), recorder.types) }
        // The profile sits on the left, the pill on the right.
        val nameRight = compose.onNodeWithText("Sam").fetchSemanticsNode().boundsInRoot.right
        val pillLeft = pill.fetchSemanticsNode().boundsInRoot.left
        assertTrue("pill ($pillLeft) right of the nickname ($nameRight)", pillLeft > nameRight)
    }

    @Test
    fun `chats sit in one recents section, with pinned above it only while a chat is pinned`() {
        val pinned = conversation("Pinned plan", pinned = true)
        val recent = listOf(conversation("Today's chat"), conversation("Old chat"))
        fun headers(chats: List<Conversation>) =
            withHeaders(chats).filterIsInstance<ConversationListItem.SectionHeader>().map { it.section }

        assertEquals(listOf(ChatSection.Pinned, ChatSection.Recents), headers(listOf(pinned) + recent))
        assertEquals(listOf(ChatSection.Recents), headers(recent))
        assertEquals(listOf(ChatSection.Pinned), headers(listOf(pinned)))
        assertNull(sectionSeparator(ConversationListItem.Item(recent[0]), null))
    }

    @Test
    fun `the chat list shows the section headings and keeps every row action`() {
        val pinned = conversation("Pinned plan", pinned = true)
        val recent = conversation("Daily brief")
        val actions = mutableListOf<String>()
        // Paging presents on AndroidUiDispatcher.Main, which an earlier test can leave wedged.
        drainAndroidUiDispatcher()
        compose.setContent {
            MaterialTheme {
                Column {
                    val items = flowOf(PagingData.from(withHeaders(listOf(pinned, recent)))).collectAsLazyPagingItems()
                    ConversationList(
                        currentId = recent.id,
                        conversations = items,
                        conversationJobs = emptyList(),
                        listState = rememberLazyListState(),
                        onClick = { actions += "open ${it.title}" },
                        onDelete = { actions += "delete" },
                        onRename = { actions += "rename" },
                        onPin = { actions += "pin" },
                        onMoveToAssistant = { actions += "assistant" },
                        onMoveToFolder = { actions += "folder" },
                        onToggleEphemeral = { actions += "incognito" },
                    )
                }
            }
        }

        compose.onNodeWithText("Pinned chats").assertExists()
        compose.onNodeWithText("Recents").assertExists()
        listOf("Today", "Yesterday", "This week", "Older").forEach { compose.onNodeWithText(it).assertDoesNotExist() }

        compose.onNodeWithText("Pinned plan").performClick()
        listOf("Pin the chat", "Make incognito", "Rename", "Move to assistant", "Move to folder", "Delete").forEach { label ->
            compose.onNodeWithText("Daily brief").performTouchInput { longClick() }
            compose.onNodeWithText(label).performClick()
        }

        assertEquals(
            listOf("open Pinned plan", "pin", "incognito", "rename", "assistant", "folder", "delete"),
            actions,
        )
    }
}
