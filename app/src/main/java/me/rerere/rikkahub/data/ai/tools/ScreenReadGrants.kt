package me.rerere.rikkahub.data.ai.tools

import java.util.concurrent.ConcurrentHashMap

/**
 * T9: screen reads that the 8-hour app grant alone approved ("Always" on a screen-read card).
 * Such a read covers that app only: read_window_tree leaves out every other window on screen (a
 * heads-up notification, a bubble, the other half of split screen). Each approval decision for a
 * screen read replaces its chat's entry for that tool, so a read approved any other way (his tap,
 * YOLO, a chat grant) reads as before.
 */
object ScreenReadGrants {
    private val granted = ConcurrentHashMap<String, String>()

    /**
     * The screen reads an 8-hour app grant covers. Not take_screenshot: its pixels hold every
     * window on screen (a heads-up code, the other half of split screen), which no filter can take
     * out, so a screenshot keeps asking and its "Always" is a chat grant.
     */
    val APP_GRANTED: Set<String> = setOf("read_window_tree", "find_node")

    /** Whether an 8-hour grant for the app in front ([foreground]) approves [toolName]: one in [APP_GRANTED], for a granted app. */
    fun appGrantApproves(toolName: String, foreground: String?, grantedPackages: Set<String>): Boolean =
        toolName in APP_GRANTED && foreground != null && foreground in grantedPackages

    private fun key(conversationId: String, toolName: String) = "$conversationId|$toolName"

    /** The decision for [toolName] in [conversationId]: [packageName] when the app grant alone approved it, else null. */
    fun record(conversationId: String, toolName: String, packageName: String?) {
        if (packageName == null) granted.remove(key(conversationId, toolName)) else granted[key(conversationId, toolName)] = packageName
    }

    /** The app a read of [toolName] in [conversationId] is limited to, or null when it is not limited. */
    fun of(conversationId: String?, toolName: String): String? = conversationId?.let { granted[key(it, toolName)] }

    /**
     * Whether the app grant alone approved a call: it is approved with the grant ([withGrant]) and
     * would not be without it ([withoutGrant]).
     */
    fun approvedByGrant(withGrant: Boolean, withoutGrant: Boolean): Boolean = withGrant && !withoutGrant
}
