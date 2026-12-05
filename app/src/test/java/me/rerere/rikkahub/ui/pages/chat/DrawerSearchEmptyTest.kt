package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkahub.testsupport.drainAndroidUiDispatcher
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** A search with no hits says so, instead of claiming there are no chats at all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DrawerSearchEmptyTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an empty search result reads no chats match`() {
        drainAndroidUiDispatcher()
        compose.setContent {
            MaterialTheme {
                Column {
                    val items = flowOf(PagingData.empty<ConversationListItem>()).collectAsLazyPagingItems()
                    ConversationList(
                        currentId = Uuid.random(),
                        conversations = items,
                        searching = true,
                        conversationJobs = emptyList(),
                        listState = rememberLazyListState(),
                    )
                }
            }
        }
        compose.onNodeWithText("No chats match").assertExists()
    }
}
