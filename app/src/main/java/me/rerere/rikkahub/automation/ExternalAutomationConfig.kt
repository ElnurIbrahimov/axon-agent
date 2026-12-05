package me.rerere.rikkahub.automation

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * DataStore-backed config for the External Automation Intent API (Phase 13).
 *
 * Security rationale: this is an EXPORTED activity / receiver path. Anything any other app
 * on the device can fire — Tasker, MacroDroid, Locale, an ADB shell call, or a malicious
 * sideloaded app — lands here. So the configuration model has to default-deny: every flag
 * starts off, and even when the master toggle is on, calls from packages NOT on the
 * trusted list show a per-call approval dialog before firing the assistant.
 *
 * Persisted fields:
 *   - enabled: bool — master toggle. Default false.
 *   - trustedPackages: Set<String> — caller package names allowed to fire intents without
 *     a per-call dialog. Other callers get a one-time approval prompt.
 *   - recentInvocations: bounded log of the last 20 calls (timestamp, caller, action,
 *     status). For Settings UI display only — does NOT contain the prompt body.
 *   - token: the secret a caller passes as the `token` extra to be trusted without a
 *     verifiable package (Tasker, MacroDroid, adb). See [tokenFlow].
 */
class ExternalAutomationConfig(context: Context) {

    private val dataStore = context.applicationContext.externalAutomationDataStore

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class InvocationLog(
        val timestampMs: Long,
        val callerPackage: String,
        val action: String,
        val status: String,
        val requestId: String? = null,
    )

    val enabledFlow: Flow<Boolean> = dataStore.data.map { it[KEY_ENABLED] ?: false }

    val trustedPackagesFlow: Flow<Set<String>> = dataStore.data.map { prefs ->
        val raw = prefs[KEY_TRUSTED_PACKAGES] ?: return@map emptySet()
        runCatching { json.decodeFromString<Set<String>>(raw) }.getOrDefault(emptySet())
    }

    val recentInvocationsFlow: Flow<List<InvocationLog>> = dataStore.data.map { prefs ->
        val raw = prefs[KEY_RECENT_INVOCATIONS] ?: return@map emptyList()
        runCatching { json.decodeFromString<List<InvocationLog>>(raw) }.getOrDefault(emptyList())
    }

    /**
     * The secret Tasker / MacroDroid pass as the `token` extra. Android does not tell this app
     * which package started it unless that app opts in, and those apps don't, so the token is
     * how their calls are recognised. It lives only in this store, which is kept out of every
     * backup, and is never shown to the model.
     */
    val tokenFlow: Flow<String?> = dataStore.data.map { prefs -> prefs[KEY_TOKEN]?.takeIf { it.isNotBlank() } }

    suspend fun token(): String? = tokenFlow.first()

    /** Replaces the token; any macro still using the old one stops being trusted. */
    suspend fun regenerateToken(): String {
        val token = newExternalAutomationToken()
        dataStore.edit { it[KEY_TOKEN] = token }
        return token
    }

    suspend fun isEnabled(): Boolean = enabledFlow.first()

    suspend fun trustedPackages(): Set<String> = trustedPackagesFlow.first()

    suspend fun setEnabled(value: Boolean) {
        dataStore.edit { it[KEY_ENABLED] = value }
    }

    suspend fun addTrustedPackage(pkg: String) {
        val cleaned = pkg.trim()
        // Enforce the caller-label format at the STORE, not only in the tool:
        // Android package identifiers only. This keeps labels like `<adb>` from ever being
        // trusted through any future writer.
        if (cleaned.isEmpty()) return
        if (!cleaned.matches(Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)*$"""))) return
        dataStore.edit { prefs ->
            val current = prefs[KEY_TRUSTED_PACKAGES]
                ?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrDefault(emptySet()) }
                ?: emptySet()
            prefs[KEY_TRUSTED_PACKAGES] = json.encodeToString(current + cleaned)
        }
    }

    suspend fun removeTrustedPackage(pkg: String) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_TRUSTED_PACKAGES]
                ?.let { runCatching { json.decodeFromString<Set<String>>(it) }.getOrDefault(emptySet()) }
                ?: emptySet()
            prefs[KEY_TRUSTED_PACKAGES] = json.encodeToString(current - pkg)
        }
    }

    /** Append [entry], keep at most [LOG_CAP] entries (FIFO). */
    suspend fun logInvocation(entry: InvocationLog) {
        dataStore.edit { prefs ->
            val current = prefs[KEY_RECENT_INVOCATIONS]
                ?.let { runCatching { json.decodeFromString<List<InvocationLog>>(it) }.getOrDefault(emptyList()) }
                ?: emptyList()
            val next = (current + entry).takeLast(LOG_CAP)
            prefs[KEY_RECENT_INVOCATIONS] = json.encodeToString(next)
        }
    }

    suspend fun clearLog() {
        dataStore.edit { it[KEY_RECENT_INVOCATIONS] = "[]" }
    }

    companion object {
        const val LOG_CAP = 20
        private val KEY_ENABLED = booleanPreferencesKey("external_automation_enabled")
        private val KEY_TRUSTED_PACKAGES = stringPreferencesKey("external_automation_trusted_packages")
        private val KEY_RECENT_INVOCATIONS = stringPreferencesKey("external_automation_recent_invocations")
        private val KEY_TOKEN = stringPreferencesKey("external_automation_token")
    }
}

private val Context.externalAutomationDataStore by preferencesDataStore(name = "external_automation")

/** A fresh caller token: 24 random bytes, URL-safe Base64 without padding (32 characters). */
internal fun newExternalAutomationToken(): String {
    val bytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
