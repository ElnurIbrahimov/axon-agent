package me.rerere.rikkahub.data.preferences

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private const val TAG = "ToolApprovalPreferences"

/** Workspace tools (created by createWorkspaceTools) are per-workspace, never
 *  per-app, so this prefix must never be granted or read from the global
 *  always-allow set. */
private const val WORKSPACE_TOOL_PREFIX = "workspace_"

private val Context.toolApprovalDataStore by preferencesDataStore(name = "tool_approval")

/**
 * Lifetime of a per-package screen-read grant. Eight hours spans
 * a work session / automation task but not "forever", and it expires on its own even if the
 * user forgets it.
 */
internal const val SCREEN_GRANT_TTL_MS = 8L * 60 * 60 * 1000

/** Serializes one screen grant as `packageName|expiresAtMs`. */
internal fun encodeScreenGrant(packageName: String, expiresAtMs: Long): String =
    "$packageName|$expiresAtMs"

/**
 * Packages with a LIVE grant at [nowMs]. Pure so expiry/format handling is unit-testable
 * without DataStore; malformed or non-numeric entries are dropped (fail closed).
 */
internal fun activeScreenPackages(stored: Set<String>, nowMs: Long): Set<String> =
    stored.mapNotNull { entry ->
        val separator = entry.lastIndexOf('|')
        if (separator <= 0) return@mapNotNull null
        val packageName = entry.substring(0, separator)
        val expiresAt = entry.substring(separator + 1).toLongOrNull() ?: return@mapNotNull null
        packageName.takeIf { expiresAt > nowMs }
    }.toSet()


/** True iff [name] is a workspace tool (reserved "workspace_" prefix, see
 *  createWorkspaceTools). Pure so the prefix rule can be unit-tested without a
 *  DataStore instance. */
internal fun isWorkspaceToolName(name: String): Boolean = name.startsWith(WORKSPACE_TOOL_PREFIX)

/** True iff [name] may sit in the global always-allow set: not a workspace tool (those are
 *  per-workspace) and a tool that may get a permanent grant at all
 *  ([me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow]: no shell, no
 *  NO_ALWAYS_ALLOW tool, no MCP relay). */
internal fun isGrantableAlways(name: String): Boolean =
    !isWorkspaceToolName(name) &&
        me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow(name)

/** Splits [stored] into (kept, removed) where removed is every entry that may not be granted
 *  permanently (see [isGrantableAlways]). Pure - backs both the read-time filter and the
 *  one-shot migration below, which is how grants stored before a tool became chat-scoped are
 *  revoked. */
internal fun migrateUngrantableToolsFrom(stored: Set<String>): Pair<Set<String>, Set<String>> {
    val removed = stored.filterNotTo(mutableSetOf(), ::isGrantableAlways)
    return (stored - removed) to removed
}

/**
 * Persistent tool-approval prefs. Two pieces:
 *
 * 1. **"Always Allow" allow-list** — per-tool grants that survive app restart until the
 *    user revokes them from Settings → Tool approvals. The HARDLINE floor still applies
 *    even with Always Allow granted.
 *
 * 2. **"I AM STUPID" global auto-approve** — single boolean that, when true, treats every
 *    tool as pre-approved across every conversation and every surface (in-app, Telegram,
 *    cron). HARDLINE STILL APPLIES — there is no override for that. This is the user's
 *    explicit "I trust the agent fully, stop asking me" escape hatch. Surfaced as a
 *    bright-red toggle behind a confirm dialog because it's a live foot-gun.
 *
 * The companion in-memory "Allow for this chat" allow-list lives in
 * [me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList] and resets on /new or app
 * process restart.
 */
class ToolApprovalPreferences(
    context: Context,
    /** The app's tool_approval store; a test passes its own. */
    private val store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> =
        context.toolApprovalDataStore,
) {
    private val K_ALWAYS_ALLOW = stringSetPreferencesKey("always_allow_tool_names")
    private val K_GLOBAL_YOLO = booleanPreferencesKey("global_auto_approve_yolo")

    // screen-READ "Always Allow" is not a global tool grant: it
    // is `package|expiresAtMs` entries scoped to the app on screen at approval time. The
    // encoding is deliberately dumb and the parser fail-closed so a corrupt entry can never
    // widen permissions.
    private val K_SCREEN_PACKAGE_GRANTS = stringSetPreferencesKey("screen_package_grants")

    /** Live (unexpired) per-package screen grants, refreshed whenever the prefs change. */
    val screenPackageGrantsFlow: Flow<Set<String>> = store.data.map {
        activeScreenPackages(it[K_SCREEN_PACKAGE_GRANTS].orEmpty(), System.currentTimeMillis())
    }

    /** Snapshot of live per-package screen grants (used by the auto-approval check). */
    suspend fun currentScreenPackageGrants(nowMs: Long = System.currentTimeMillis()): Set<String> =
        activeScreenPackages(store.data.first()[K_SCREEN_PACKAGE_GRANTS].orEmpty(), nowMs)

    /**
     * Records an "Always Allow" for a screen-read tool as a grant for [packageName] only,
     * expiring after [ttlMs]. Expired entries are pruned on every write.
     */
    suspend fun grantScreenPackage(
        packageName: String,
        ttlMs: Long = SCREEN_GRANT_TTL_MS,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val packageId = packageName.trim().takeIf { it.isNotEmpty() } ?: return
        store.edit { prefs ->
            val live = prefs[K_SCREEN_PACKAGE_GRANTS].orEmpty()
                .filter { entry -> activeScreenPackages(setOf(entry), nowMs).isNotEmpty() }
            prefs[K_SCREEN_PACKAGE_GRANTS] = live
                .filterNot { it.substringBefore('|') == packageId }
                .toSet() + encodeScreenGrant(packageId, nowMs + ttlMs)
        }
    }

    suspend fun revokeScreenPackage(packageName: String) {
        store.edit { prefs ->
            prefs[K_SCREEN_PACKAGE_GRANTS] = prefs[K_SCREEN_PACKAGE_GRANTS].orEmpty()
                .filterNot { it.substringBefore('|') == packageName }
                .toSet()
        }
    }

    // Filtered on every read: a stale workspace_-prefixed entry (from before this
    // filtering existed) must never resurface in the settings list or an auto-approve
    // check, even before the lazy migration below gets a chance to persist the cleanup.
    val alwaysAllowFlow: Flow<Set<String>> = store.data.map {
        migrateUngrantableToolsFrom(it[K_ALWAYS_ALLOW].orEmpty()).first
    }

    /** Live flow of the "I AM STUPID" global auto-approve flag. Default false. */
    val globalYoloFlow: Flow<Boolean> = store.data.map {
        it[K_GLOBAL_YOLO] ?: false
    }

    suspend fun current(): Set<String> = migrateAwayWorkspaceTools()

    /**
     * True when [toolName] holds an Always grant that still counts: a grant is honoured only for
     * a tool that may have one now, so grants older builds stored for MCP tools and browser
     * actions ask again.
     */
    suspend fun hasAlwaysGrant(toolName: String): Boolean =
        toolName in current() && me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow(toolName)

    /** Snapshot read of the YOLO flag. Used by the per-call auto-approval check. */
    suspend fun currentYolo(): Boolean = globalYoloFlow.first()

    suspend fun setYolo(enabled: Boolean) {
        store.edit { it[K_GLOBAL_YOLO] = enabled }
    }

    suspend fun grantAlways(toolName: String) {
        // Workspace tools are per-workspace, not per-app; ChatService routes those
        // through WorkspaceRepository.setToolApproval instead, so this should never be
        // called with one. Refuse rather than silently poisoning the global set.
        if (!isGrantableAlways(toolName)) {
            Log.w(TAG, "refusing to add '$toolName' to the global always-allow set")
            return
        }
        store.edit { it[K_ALWAYS_ALLOW] = (it[K_ALWAYS_ALLOW].orEmpty()) + toolName }
    }

    /** One-shot lazy migration: strips any stale workspace_-prefixed entry out of the
     *  persisted always-allow set (left over from before this filtering existed) and
     *  persists the cleanup. Cheap on the steady-state path: only opens a write
     *  transaction when there is actually something to remove. */
    private suspend fun migrateAwayWorkspaceTools(): Set<String> {
        val stored = store.data.first()[K_ALWAYS_ALLOW].orEmpty()
        val (_, removed) = migrateUngrantableToolsFrom(stored)
        if (removed.isEmpty()) return stored
        // Return the post-edit snapshot, not the pre-edit `stored` read above: a concurrent
        // grantAlways landing between that read and this edit is persisted by DataStore's
        // read-modify-write but would otherwise be dropped from this call's return value.
        val result = store.edit { prefs ->
            val (cleaned, actuallyRemoved) = migrateUngrantableToolsFrom(prefs[K_ALWAYS_ALLOW].orEmpty())
            if (actuallyRemoved.isNotEmpty()) {
                Log.i(TAG, "removing grants that may not be permanent from always-allow: $actuallyRemoved")
                prefs[K_ALWAYS_ALLOW] = cleaned
            }
        }
        return migrateUngrantableToolsFrom(result[K_ALWAYS_ALLOW].orEmpty()).first
    }

    suspend fun revoke(toolName: String) {
        store.edit { it[K_ALWAYS_ALLOW] = (it[K_ALWAYS_ALLOW].orEmpty()) - toolName }
    }

    suspend fun revokeAll() {
        store.edit { it.remove(K_ALWAYS_ALLOW) }
    }
}
