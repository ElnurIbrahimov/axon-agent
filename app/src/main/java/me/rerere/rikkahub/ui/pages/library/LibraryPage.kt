package me.rerere.rikkahub.ui.pages.library

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import me.rerere.rikkahub.ui.components.ui.AppSnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppTabs
import me.rerere.rikkahub.ui.pages.artifact.ArtifactGallery
import me.rerere.rikkahub.ui.pages.favorite.FavoritesList
import me.rerere.rikkahub.utils.only

@Serializable
enum class LibraryTab { Artifacts, Favorites }

/** Library: the saved artifacts and the favourite messages, one page with two tabs. */
@Composable
fun LibraryPage(initialTab: LibraryTab) {
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    val snackbarHostState = remember { SnackbarHostState() }
    LibraryScreen(
        tab = tab,
        onTabChange = { tab = it },
        snackbarHostState = snackbarHostState,
        artifacts = { padding, scope -> ArtifactGallery(padding = padding, snackbarHostState = snackbarHostState, scope = scope) },
        favorites = { padding, scope -> FavoritesList(padding = padding, snackbarHostState = snackbarHostState, scope = scope) },
    )
}

@Composable
internal fun LibraryScreen(
    tab: LibraryTab,
    onTabChange: (LibraryTab) -> Unit,
    snackbarHostState: SnackbarHostState,
    artifacts: @Composable (PaddingValues, CoroutineScope) -> Unit,
    favorites: @Composable (PaddingValues, CoroutineScope) -> Unit,
) {
    // A tab switch disposes the hidden body, so its delete-and-undo flows run in this scope
    // instead of their own, and its scroll position and search are kept in the state holder.
    val scope = rememberCoroutineScope()
    val tabStates = rememberSaveableStateHolder()
    AppPage(
        title = stringResource(R.string.library_title),
        snackbarHost = { AppSnackbarHost(hostState = snackbarHostState) },
    ) { padding ->
        // Lazy slices of the page padding: read at layout, so the collapsing title does not
        // recompose the tabs and the body on every frame.
        val sides = padding.only(start = true, end = true)
        Column(modifier = Modifier.fillMaxSize().padding(padding.only(top = true))) {
            AppTabs(
                tabs = listOf(stringResource(R.string.artifact_gallery_title), stringResource(R.string.favorite_page_title)),
                selectedIndex = tab.ordinal,
                onSelect = { onTabChange(LibraryTab.entries[it]) },
                modifier = Modifier
                    .padding(sides)
                    .padding(bottom = 8.dp),
            )
            val body = padding.only(start = true, end = true, bottom = true)
            tabStates.SaveableStateProvider(tab) {
                when (tab) {
                    LibraryTab.Artifacts -> artifacts(body, scope)
                    LibraryTab.Favorites -> favorites(body, scope)
                }
            }
        }
    }
}
