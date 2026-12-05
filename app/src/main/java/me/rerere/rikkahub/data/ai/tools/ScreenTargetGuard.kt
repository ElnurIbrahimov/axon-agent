package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * F8 - screens the agent never taps or types into. Before this only Termux was refused, so a
 * screen tool could press Axon's own approve buttons and settings, Android's permission and
 * install dialogs, the accessibility pages that grant this very service, a password manager, or
 * the Approve action of Axon's own notification in the shade. Pure: the caller resolves which
 * window the action lands in ([ScreenTarget]).
 */
object ScreenTargetGuard {

    enum class Reason(val error: String, val detail: String, val recovery: String) {
        TERMUX(TermuxScreenGuard.ERROR, TermuxScreenGuard.DETAIL, TermuxScreenGuard.RECOVERY),
        SELF(
            "own_screen_refused",
            "Axon itself is on screen. The agent never taps or types into its own approvals, settings or chats.",
            "Tell the owner what to change in Axon, or use the tool that does it (its approval shows what it does).",
        ),
        SECURITY(
            "security_screen_refused",
            "A permission, install or accessibility screen is in front. Those choices are the owner's.",
            "Tell the owner what to allow and why. Never tap through these screens.",
        ),
        PASSWORDS(
            "password_manager_refused",
            "A password manager is on screen.",
            "Ask the owner to fill it in themselves.",
        ),
        APPROVAL_SHADE(
            "approval_shade_refused",
            "An Axon approval is waiting in the notification shade. The agent never answers its own approvals.",
            "Wait for the owner's decision.",
        ),
    }

    /** Where an action lands: the window's package and its title, and whether Axon has an approval notice up. */
    data class ScreenTarget(val packageName: String?, val windowTitle: String? = null, val approvalInShade: Boolean = false)

    private const val SELF_PREFIX = "excp.rikkahub"
    private const val SYSTEM_UI = "com.android.systemui"

    /** Permission, install and privileged-shell surfaces (stock, Google and Samsung builds). */
    internal val SECURITY_PACKAGES: Set<String> = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "moe.shizuku.privileged.api",
        // One UI's Accessibility settings (where accessibility services are turned on and off) live
        // in their own app, not in Settings, so the title check below never sees them.
        "com.samsung.accessibility",
    )

    private val SETTINGS_PACKAGES: Set<String> = setOf("com.android.settings", "com.samsung.android.settings")

    /** Settings pages that hand out powers over the phone (by the window's title). */
    private val PRIVILEGE_TITLE = Regex(
        "(?i)accessibility|device admin|install unknown apps|special access|display over other apps|appear on top|" +
            "usage access|notification access|modify system settings|all files access",
    )

    /** Password managers and authenticators (the recorder's list). */
    internal val PASSWORD_PACKAGES: List<String> = listOf(
        "com.1password", "com.agilebits", "com.bitwarden", "com.x8bit.bitwarden", "com.lastpass", "com.dashlane",
        "com.onepassword", "com.keepersecurity", "com.authy", "com.google.android.apps.authenticator",
        // Samsung Pass (also matches its autofill package, com.samsung.android.samsungpassautofill).
        "com.samsung.android.samsungpass",
    )

    fun reasonFor(target: ScreenTarget): Reason? {
        val pkg = target.packageName?.takeIf { it.isNotBlank() } ?: return null
        return when {
            TermuxScreenGuard.isTermux(pkg) -> Reason.TERMUX
            pkg == SELF_PREFIX || pkg.startsWith("$SELF_PREFIX.") -> Reason.SELF
            pkg in SECURITY_PACKAGES -> Reason.SECURITY
            pkg in SETTINGS_PACKAGES && target.windowTitle?.let(PRIVILEGE_TITLE::containsMatchIn) == true -> Reason.SECURITY
            PASSWORD_PACKAGES.any { pkg.startsWith(it) } -> Reason.PASSWORDS
            pkg == SYSTEM_UI && target.approvalInShade -> Reason.APPROVAL_SHADE
            else -> null
        }
    }

    fun refusal(reason: Reason): JsonObject = buildJsonObject {
        put("error", reason.error)
        put("detail", reason.detail)
        put("recovery", reason.recovery)
    }

    /** A notification key ("user|package|id|tag|uid") that belongs to Axon itself. */
    fun isOwnNotificationKey(key: String): Boolean {
        val pkg = key.split('|').getOrNull(1) ?: return false
        return pkg == SELF_PREFIX || pkg.startsWith("$SELF_PREFIX.")
    }
}
