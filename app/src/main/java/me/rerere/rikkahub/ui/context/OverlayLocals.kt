package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.dokar.sonner.rememberToasterState

/**
 * For Markdown drawn outside the app's main window (the floating assistant, the quick reply
 * sheet): a code block reads the navigator and the toaster, which only the main window
 * provides, and threw without them. Here navigation is a no-op and toasts go nowhere.
 */
@Composable
fun OverlayChatLocals(content: @Composable () -> Unit) {
    val navigator = remember { Navigator(mutableListOf()) }
    val toaster = rememberToasterState()
    CompositionLocalProvider(
        LocalNavController provides navigator,
        LocalToaster provides toaster,
        content = content,
    )
}
