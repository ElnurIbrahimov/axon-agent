package me.rerere.rikkahub.ui.pages.chat

import androidx.lifecycle.SavedStateHandle

/**
 * The text and files a chat was opened with (a share, a workflow's "Fix it" or "Edit") go into the
 * input once. They were applied each time the chat screen came back into view, so returning from a
 * settings page pasted the shared text and files again over what the user had typed.
 */
class RouteArgsOnce(private val handle: SavedStateHandle) {
    /** True the first time only, for this chat screen, also across the app being restored. */
    fun claim(): Boolean {
        if (handle.get<Boolean>(KEY) == true) return false
        handle[KEY] = true
        return true
    }

    private companion object {
        const val KEY = "route_args_applied"
    }
}
