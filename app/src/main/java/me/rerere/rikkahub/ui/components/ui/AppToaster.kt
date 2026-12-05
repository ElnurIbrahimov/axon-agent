package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dokar.sonner.Toaster
import com.dokar.sonner.ToasterState
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces

/** Clears the chat composer, so a toast never covers what is being typed. */
private val ToastAboveComposer = 88.dp

private val ToastShape = RoundedCornerShape(16.dp)

/**
 * The app's one toast: a Clay card near the bottom, above the composer and the keyboard, with
 * no loud colours and no close button (a swipe dismisses it). Its own composable so the
 * keyboard inset read here doesn't recompose the screen around it.
 */
@Composable
fun AppToaster(state: ToasterState) {
    val dark = LocalDarkMode.current
    val surfaces = MaterialTheme.appSurfaces
    val onSurface = MaterialTheme.colorScheme.onSurface
    val bottomInset = WindowInsets.ime.union(WindowInsets.navigationBars).asPaddingValues().calculateBottomPadding()
    Toaster(
        state = state,
        darkTheme = dark,
        richColors = false,
        showCloseButton = false,
        alignment = Alignment.BottomCenter,
        contentColor = { onSurface },
        background = { SolidColor(surfaces.card) },
        border = { BorderStroke(Dp.Hairline, surfaces.cardBorder) },
        shape = { ToastShape },
        elevation = if (dark) 0.dp else 8.dp,
        shadowAmbientColor = surfaces.cardShadow,
        shadowSpotColor = surfaces.cardShadow,
        containerPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = bottomInset + ToastAboveComposer),
    )
}

/** The pages that need an Undo button keep their snackbar, drawn as the same card as the toast. */
@Composable
fun AppSnackbarHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    SnackbarHost(hostState = hostState, modifier = modifier) { data ->
        Snackbar(
            snackbarData = data,
            modifier = Modifier.softShadow(ToastShape),
            shape = ToastShape,
            containerColor = surfaces.card,
            contentColor = colors.onSurface,
            actionColor = colors.primary,
            actionContentColor = colors.primary,
            dismissActionContentColor = colors.onSurfaceVariant,
        )
    }
}
