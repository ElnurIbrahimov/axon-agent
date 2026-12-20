package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The package of this app in every build (the debug, foss and benchmark builds add a suffix to it).
 * One value for every check that must know Axon's own windows and clicks; `PackagePrefixTest`
 * keeps it the build's application id.
 */
internal const val AXON_PACKAGE_PREFIX = "excp.rikkahub"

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
        /** T6: no window under the action could be read (a screen change was under way), so where it lands is unknown. */
        UNREADABLE(
            "screen_not_readable",
            "The screen could not be read just now, so it is unknown which app this action would land in.",
            "Wait a moment, read the screen again, then retry.",
        ),
    }

    /** Where an action lands: the window's package and its title, and whether Axon has an approval notice up. */
    data class ScreenTarget(val packageName: String?, val windowTitle: String? = null, val approvalInShade: Boolean = false)

    private const val SELF_PREFIX = AXON_PACKAGE_PREFIX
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

    internal val SETTINGS_PACKAGES: Set<String> = setOf("com.android.settings", "com.samsung.android.settings")

    /**
     * Settings pages that hand out powers over the phone, by the window's title in lower case.
     * T5 added developer options and wireless debugging (ADB is a shell on the phone), VPN, Private
     * DNS, default apps and Pixel's "Device & app notifications", in English, Azerbaijani and Russian.
     */
    private val PRIVILEGE_TITLE = Regex(
        "accessibility|device admin|install unknown apps|special access|display over other apps|appear on top|" +
            "usage access|notification access|modify system settings|all files access|" +
            "developer options|wireless debugging|vpn|private dns|default apps|device (?:&|and) app notifications|" +
            "tərtibatçı|developer seçimləri|simsiz sazlama|şəxsi dns|defolt tətbiqlər|cihaz və tətbiq bildirişləri|" +
            "для разработчиков|параметры разработчика|отладка по wi-fi|беспроводная отладка|" +
            "персональный dns|частный dns|приложения по умолчанию|уведомления (?:на )?устройств",
    )

    /**
     * T5: the same pages by the activity class launch_activity names (a window's title may not say
     * which page it is), matched on the class's own name in lower case.
     */
    private val PRIVILEGE_ACTIVITY = Regex(
        "accessibility|deviceadmin|unknownsources|manageexternalsources|specialaccess|overlay|usageaccess|" +
            "notificationaccess|notificationlistener|writesettings|allfiles|manageexternalstorage|" +
            "development|developer|wirelessdebug|adbwireless|vpn|privatedns|defaultapp|manageassist",
    )

    /** T5: why launch_activity may not open [activity] of [packageName] directly; null when it may. */
    fun launchRefusal(packageName: String, activity: String): Reason? {
        if (packageName in SECURITY_PACKAGES) return Reason.SECURITY
        if (packageName !in SETTINGS_PACKAGES) return null
        val name = activity.substringAfterLast('.').lowercase()
        return if (PRIVILEGE_ACTIVITY.containsMatchIn(name)) Reason.SECURITY else null
    }

    /** Password managers and authenticators (the recorder's list). */
    internal val PASSWORD_PACKAGES: List<String> = listOf(
        "com.1password", "com.agilebits", "com.bitwarden", "com.x8bit.bitwarden", "com.lastpass", "com.dashlane",
        "com.onepassword", "com.keepersecurity", "com.authy", "com.google.android.apps.authenticator",
        // Samsung Pass (also matches its autofill package, com.samsung.android.samsungpassautofill).
        "com.samsung.android.samsungpass",
    )

    /** Why an action may not land on [target]; T6: one whose app can't be read is refused, not let through. */
    fun reasonFor(target: ScreenTarget): Reason? {
        val pkg = target.packageName?.takeIf { it.isNotBlank() } ?: return Reason.UNREADABLE
        return when {
            TermuxScreenGuard.isTermux(pkg) -> Reason.TERMUX
            pkg == SELF_PREFIX || pkg.startsWith("$SELF_PREFIX.") -> Reason.SELF
            pkg in SECURITY_PACKAGES -> Reason.SECURITY
            pkg in SETTINGS_PACKAGES && target.windowTitle?.let { PRIVILEGE_TITLE.containsMatchIn(it.lowercase()) } == true -> Reason.SECURITY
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
