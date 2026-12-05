package me.rerere.rikkahub.ui.components.nav

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.ui.res.stringResource
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalNavController

/** A plain back arrow; the filled round button read as one more grey blob in the header. */
@Composable
fun BackButton(
    modifier: Modifier = Modifier,
    /** False where page back handlers mean "back inside the page" (web history): the arrow leaves. */
    honourGuards: Boolean = true,
) {
    val navController = LocalNavController.current
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    IconButton(
        onClick = {
            // The same back as the gesture, so a page's "discard changes?" guard (its
            // BackHandler) runs first; it used to pop straight past every guard.
            if (honourGuards && backDispatcher != null && backDispatcher.hasEnabledCallbacks()) {
                backDispatcher.onBackPressed()
            } else {
                navController.popBackStack()
            }
        },
        modifier = modifier,
        colors = IconButtonDefaults.iconButtonColors(containerColor = MaterialTheme.appSurfaces.raised),
    ) {
        Icon(
            imageVector = HugeIcons.ArrowLeft01,
            contentDescription = stringResource(R.string.back)
        )
    }
}
