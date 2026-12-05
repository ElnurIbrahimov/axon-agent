package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen

class Navigator(private val backStack: MutableList<NavKey>) {
    fun navigate(screen: Screen, builder: NavigateOptionsBuilder.() -> Unit = {}) {
        val options = NavigateOptionsBuilder().apply(builder)

        options.popUpToScreen?.let { target ->
            val targetIndex = backStack.indexOfLast { it == target }
            if (targetIndex != -1) {
                val removeFromIndex = if (options.popUpToInclusive) targetIndex else targetIndex + 1
                repeat(backStack.size - removeFromIndex) {
                    backStack.removeLastOrNull()
                }
            }
        }

        if (options.launchSingleTop && backStack.lastOrNull() == screen) {
            return
        }

        backStack.add(screen)
    }

    fun clearAndNavigate(screen: Screen) {
        backStack.clear()
        backStack.add(screen)
    }

    fun popBackStack() {
        if (backStack.size > 1) backStack.removeLastOrNull()
    }

    /**
     * Leaves the top screen for [screen]: back to the screen below when [isTarget] says it is that
     * screen, else [screen] takes the top's place. Never a second copy, and a top screen alone on
     * the stack is replaced rather than left with no way back (an aside going back to its room).
     */
    fun leaveTo(screen: Screen, isTarget: (NavKey) -> Boolean = { it == screen }) {
        val below = backStack.getOrNull(backStack.lastIndex - 1)
        when {
            below != null && isTarget(below) -> backStack.removeLastOrNull()
            backStack.isEmpty() -> backStack.add(screen)
            else -> backStack[backStack.lastIndex] = screen
        }
    }

    /**
     * Opens [screen] in the open chat's place (a drawer pick, New chat, a room switch), so chats do
     * not pile up behind Back. The open chat again with nothing to add changes nothing; an older
     * entry of the same chat lower down is dropped, so a chat is never listed twice. Over a
     * non-chat screen it pushes.
     */
    fun switchChat(screen: Screen.Chat) {
        val top = backStack.lastOrNull()
        if (top is Screen.Chat && top.id == screen.id && screen.text == null && screen.files.isEmpty() && screen.nodeId == null) return
        for (i in backStack.lastIndex - 1 downTo 0) {
            val key = backStack[i]
            if (key is Screen.Chat && key.id == screen.id) backStack.removeAt(i)
        }
        if (top is Screen.Chat) backStack[backStack.lastIndex] = screen else backStack.add(screen)
    }

    /**
     * A chat was deleted: its entries further down go, and when it is the open chat [next] takes
     * its place, so Back never shows the deleted chat again (its screen held a dead session).
     */
    fun dropDeletedChat(id: String, next: Screen.Chat?) {
        val top = backStack.lastOrNull()
        for (i in backStack.lastIndex - 1 downTo 0) {
            val key = backStack[i]
            if (key is Screen.Chat && key.id == id) backStack.removeAt(i)
        }
        if (top is Screen.Chat && top.id == id && next != null) backStack[backStack.lastIndex] = next
    }
}

class NavigateOptionsBuilder {
    internal var popUpToScreen: Screen? = null
    internal var popUpToInclusive: Boolean = false
    var launchSingleTop: Boolean = false

    fun popUpTo(screen: Screen, builder: PopUpToBuilder.() -> Unit = {}) {
        val options = PopUpToBuilder().apply(builder)
        popUpToScreen = screen
        popUpToInclusive = options.inclusive
    }
}

class PopUpToBuilder {
    var inclusive: Boolean = false
}

/**
 * The conversation the current screen belongs to, when there is one.
 *
 * Artifacts saved from the chat carried no `conversationId` at all, so the per-conversation list
 * in the artifact gallery was permanently empty: the row existed, the query was correct, and every
 * save wrote NULL. Threading the id through `MarkdownText` would touch every call site of the
 * markdown renderer; a composition local is the one place chat-scoped UI can read it from.
 */
val LocalConversationId = compositionLocalOf<String?> { null }

val LocalNavController = compositionLocalOf<Navigator> {
    error("No Navigator provided")
}
