package me.rerere.rikkahub.ui.pages.library

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.pages.artifact.ArtifactGallery
import me.rerere.rikkahub.ui.pages.artifact.ArtifactVM
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Library holds the artifacts and the favourites; the old routes open it on their own tab. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryPageTest {

    @get:Rule
    val compose = createComposeRule()

    private fun render(initial: LibraryTab) {
        compose.setContent {
            var tab by remember { mutableStateOf(initial) }
            // The app's root provides the toaster too (a gallery tile reports a failed pin there).
            CompositionLocalProvider(
                LocalNavController provides Navigator(mutableListOf(Screen.Library())),
                me.rerere.rikkahub.ui.context.LocalToaster provides com.dokar.sonner.rememberToasterState(),
            ) {
                MaterialTheme {
                    LibraryScreen(
                        tab = tab,
                        onTabChange = { tab = it },
                        snackbarHostState = remember { SnackbarHostState() },
                        artifacts = { _, _ -> Text("artifact gallery") },
                        favorites = { _, _ -> Text("favourite messages") },
                    )
                }
            }
        }
    }

    @Test
    fun `artifacts show first and the favorites tab switches the body`() {
        render(LibraryTab.Artifacts)

        // The large title can sit in both rows of the app bar, so take the first match.
        compose.onAllNodesWithText("Library").onFirst().assertExists()
        compose.onNodeWithText("artifact gallery").assertExists()
        compose.onNodeWithText("Favorites").performClick()
        compose.onNodeWithText("favourite messages").assertExists()
        compose.onNodeWithText("artifact gallery").assertDoesNotExist()
    }

    @Test
    fun `the favorites route opens on its tab`() {
        render(LibraryTab.Favorites)

        compose.onNodeWithText("Favorites").assertIsSelected()
        compose.onNodeWithText("favourite messages").assertExists()
    }

    @Test
    fun `the library route defaults to artifacts`() {
        assertEquals(LibraryTab.Artifacts, Screen.Library().tab)
    }

    private var db: AppDatabase? = null
    private var galleryVm: ArtifactVM? = null

    @After
    fun tearDown() {
        galleryVm?.viewModelScope?.cancel()
        db?.close()
    }

    private fun string(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    /** The real gallery on an in-memory database, holding one saved artifact titled "Piano". */
    @OptIn(ExperimentalTestApi::class)
    private fun renderGallery() {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { db = it }
        val repository = ArtifactRepository(database.artifactDao())
        runBlocking { repository.save(kind = "html", content = "<html><title>Piano</title></html>", source = "test") }
        val vm = ArtifactVM(repository).also { galleryVm = it }
        compose.setContent {
            var tab by remember { mutableStateOf(LibraryTab.Artifacts) }
            val host = remember { SnackbarHostState() }
            // The app's root provides the toaster too (a gallery tile reports a failed pin there).
            CompositionLocalProvider(
                LocalNavController provides Navigator(mutableListOf(Screen.Library())),
                me.rerere.rikkahub.ui.context.LocalToaster provides com.dokar.sonner.rememberToasterState(),
            ) {
                MaterialTheme {
                    LibraryScreen(
                        tab = tab,
                        onTabChange = { tab = it },
                        snackbarHostState = host,
                        artifacts = { padding, scope ->
                            ArtifactGallery(padding = padding, snackbarHostState = host, scope = scope, vm = vm)
                        },
                        favorites = { _, _ -> Text("favourite messages") },
                    )
                }
            }
        }
        compose.waitUntilAtLeastOneExists(hasText("Piano"), timeoutMillis = 5_000)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a deleted artifact keeps its undo across a tab switch`() {
        renderGallery()

        compose.onNodeWithContentDescription(string(R.string.accessibility_more_options)).performClick()
        compose.onNodeWithText(string(R.string.artifact_delete)).performClick()
        compose.onAllNodesWithText(string(R.string.delete)).filterToOne(hasClickAction()).performClick()
        compose.waitUntilAtLeastOneExists(hasText(string(R.string.memory_undo_action)), timeoutMillis = 5_000)

        compose.onNodeWithText(string(R.string.favorite_page_title)).performClick()
        compose.onNodeWithText("favourite messages").assertExists()
        compose.onNodeWithText(string(R.string.memory_undo_action)).assertExists().performClick()

        compose.onNodeWithText(string(R.string.artifact_gallery_title)).performClick()
        compose.waitUntilAtLeastOneExists(hasText("Piano"), timeoutMillis = 5_000)
    }

    @Test
    fun `the gallery search survives a tab switch`() {
        renderGallery()

        compose.onNode(hasSetTextAction()).performTextInput("Pia")
        compose.onNodeWithText(string(R.string.favorite_page_title)).performClick()
        compose.onNodeWithText(string(R.string.artifact_gallery_title)).performClick()

        compose.onNode(hasSetTextAction()).assert(hasText("Pia"))
    }
}
