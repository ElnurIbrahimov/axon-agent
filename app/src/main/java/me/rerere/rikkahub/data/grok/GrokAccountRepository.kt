package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

class GrokAccountRepository internal constructor(
    private val store: GrokStateStore,
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val mutex = Mutex()
    private val refreshLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private var state = store.read().let { stored ->
        stored.copy(
            accounts = stored.accounts.map { account ->
                if (
                    account.tokenStatus != GrokTokenStatus.INVALID &&
                    account.expiresAt <= System.currentTimeMillis()
                ) {
                    account.copy(tokenStatus = GrokTokenStatus.EXPIRED)
                } else {
                    account
                }
            }
        )
    }
    private val _accounts = MutableStateFlow(state.accounts)
    val accounts: StateFlow<List<GrokAccount>> = _accounts.asStateFlow()

    suspend fun saveLogin(tokenJson: String): GrokAccount = mutex.withLock {
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
            ?: error("Missing access token")
        val identity = parseGrokIdentity(
            token = token["id_token"]?.jsonPrimitive?.contentOrNull ?: accessToken,
            json = json,
        )
        val now = System.currentTimeMillis()
        val existing = state.accounts.firstOrNull {
            (it.userId.isNotBlank() && it.userId == identity.userId) ||
                (it.email.isNotBlank() && it.email == identity.email)
        }
        val account = GrokAccount(
            id = existing?.id ?: identity.userId.ifBlank { identity.email }.ifBlank { accessToken.take(16) },
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            accessToken = accessToken,
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: existing?.refreshToken
                ?: error("Missing refresh token"),
            expiresAt = now + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            enabled = existing?.enabled ?: true,
            tokenStatus = GrokTokenStatus.AVAILABLE,
            usage = existing?.usage,
        )
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == account.id } + account
            )
        )
        account
    }

    suspend fun acquireAccount(): GrokAccount {
        if (state.accounts.isEmpty()) error("No Grok account is signed in")
        // Keep the refresh cause for the terminal error.
        var lastRefreshError: Throwable? = null
        repeat(state.accounts.size) {
            val candidate = mutex.withLock {
                val index = selectGrokAccountIndex(
                    accounts = state.accounts,
                    startIndex = state.nextAccountIndex,
                ) ?: error("No available Grok account")
                val picked = state.accounts[index]
                // P12: the rotation index lives in memory; the next write of the accounts carries it.
                state = state.copy(nextAccountIndex = (index + 1) % state.accounts.size)
                picked
            }
            // The NETWORK refresh runs
            // OUTSIDE the account mutex: holding the lock across a slow token endpoint
            // serialized every generation start behind one refresh. The double-checked
            // write inside ensureFreshDoubleChecked keeps concurrent refreshes safe.
            val fresh = runCatching { ensureFreshDoubleChecked(candidate) }
                .onFailure {
                    // Stop pressed during the refresh: a stop, not "no account" after trying the next one.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    lastRefreshError = it
                }
                .getOrNull() ?: return@repeat
            return fresh
        }
        error("No available Grok account" + (lastRefreshError?.let { " (last refresh failed: ${it.message})" } ?: ""))
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    suspend fun markInvalid(accountId: String) = mutex.withLock {
        replaceAccount(accountId) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
    }

    suspend fun delete(accountId: String) = mutex.withLock {
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == accountId },
                nextAccountIndex = 0,
            )
        )
    }

    suspend fun refreshAccount(accountId: String): GrokAccount {
        // Resolve the candidate under a short lock, then run the
        // token + usage networks outside it (same shape as the Gemini repository fix).
        val candidate = mutex.withLock {
            state.accounts.firstOrNull { it.id == accountId }
                ?: error("Grok account not found")
        }
        val fresh = ensureFreshDoubleChecked(candidate, force = true)
        return runCatching { fetchUsage(fresh) }.getOrDefault(fresh)
    }

    /**
     * xAI can refuse an access token before it expires, so refresh once: returns the account with
     * a new token, or null when the refresh failed (a refused refresh token makes the account
     * INVALID).
     */
    suspend fun refreshAfterUnauthorized(account: GrokAccount): GrokAccount? =
        runCatching { ensureFreshDoubleChecked(account, force = true) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()

    suspend fun refreshAll() {
        accounts.value.forEach { account ->
            runCatching { refreshAccount(account.id) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    /**
     * Lock-free refresh used by [acquireAccount] and
     * [refreshAccount]: the HTTP call runs outside [mutex]; only the final state write takes
     * the lock, and a token refreshed by a concurrent caller while this one was on the wire
     * wins (double-checked locking, same contract as GeminiAccountRepository).
     */
    private suspend fun ensureFreshDoubleChecked(
        account: GrokAccount,
        force: Boolean = false,
    ): GrokAccount {
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }
        // One refresh per account at a time. xAI rotates the refresh token, so a second refresh
        // with the same token is refused, and that refusal used to mark an account INVALID that
        // the first refresh had just renewed.
        return refreshLocks.getOrPut(account.id) { Mutex() }.withLock refresh@{
            val current = mutex.withLock { state.accounts.firstOrNull { it.id == account.id } } ?: account
            if (
                current.accessToken != account.accessToken &&
                current.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS
            ) {
                return@refresh current
            }
            // NonCancellable from the request through the write: xAI rotates the refresh token
            // the moment it answers, so a refresh cancelled in between (a closing screen, the call
            // timeout) lost the only valid token and the account went INVALID on the next one.
            withContext(kotlinx.coroutines.NonCancellable) {
                val refreshed = try {
                    refreshNetwork(current)
                } catch (auth: GrokRefreshAuthException) {
                    // Only the refresh token that was refused is dead; one stored since then is not.
                    val renewed = mutex.withLock {
                        val stored = state.accounts.firstOrNull { it.id == account.id }
                        if (stored != null && stored.refreshToken != current.refreshToken) {
                            stored
                        } else {
                            replaceAccount(account.id) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
                            null
                        }
                    }
                    return@withContext renewed ?: throw auth
                }
                // P12: only the token fields; an enable/disable made during the refresh stays.
                mutex.withLock {
                    replaceAccount(account.id) {
                        it.copy(
                            accessToken = refreshed.accessToken,
                            refreshToken = refreshed.refreshToken,
                            expiresAt = refreshed.expiresAt,
                            tokenStatus = refreshed.tokenStatus,
                        )
                    }
                    state.accounts.firstOrNull { it.id == account.id } ?: refreshed
                }
            }
        }
    }

    /** Network-only token refresh; never writes [state] (see ensureFreshDoubleChecked). */
    private suspend fun refreshNetwork(account: GrokAccount): GrokAccount {
        val response = withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", GrokOAuthManager.CLIENT_ID)
                .add("refresh_token", account.refreshToken)
                .build()
            client.newCall(
                Request.Builder()
                    .url(GrokOAuthManager.TOKEN_URL)
                    .post(body)
                    .build()
            ).await()
        }
        val responseBody = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        if (!response.isSuccessful) {
            if (isGrokRefreshAuthenticationFailure(response.code, responseBody, json)) {
                throw GrokRefreshAuthException("Token refresh failed: ${response.code}")
            }
            error("Token refresh failed: ${response.code}")
        }
        val token = json.parseToJsonElement(responseBody).jsonObject
        return account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            // xAI rotates the refresh_token on every refresh.
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = GrokTokenStatus.AVAILABLE,
        )
    }

    private suspend fun fetchUsage(account: GrokAccount): GrokAccount {
        val credits = withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(CREDITS_URL).grokBillingHeaders(account).get().build()
            ).await()
        }
        if (!credits.isSuccessful) {
            if (credits.code == 401) {
                mutex.withLock {
                    replaceAccount(account.id) { it.copy(tokenStatus = GrokTokenStatus.INVALID) }
                }
            }
            error("Failed to fetch Grok usage: ${credits.code}")
        }
        val snapshot = parseGrokCreditsUsage(
            json.parseToJsonElement(me.rerere.ai.util.HttpBodyLimit.readCappedString(credits, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)).jsonObject
        )
        // Plan name is best-effort — never fail a usage refresh just because /settings is down.
        val planName = runCatching {
            val settings = withContext(Dispatchers.IO) {
                client.newCall(
                    Request.Builder().url(SETTINGS_URL).grokBillingHeaders(account).get().build()
                ).await()
            }
            if (settings.isSuccessful) {
                parseGrokPlanName(json.parseToJsonElement(me.rerere.ai.util.HttpBodyLimit.readCappedString(settings, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)).jsonObject)
            } else {
                null
            }
        }.getOrNull()
        val usage = snapshot.copy(planName = planName ?: account.usage?.planName)
        // Only the write takes the lock; the billing/settings networks above run outside it in
        // refreshAccount. Only the usage fields are written: the whole `account` snapshot taken
        // before those calls could put back a token another request had just refreshed.
        return mutex.withLock {
            replaceAccount(account.id) { it.copy(tokenStatus = GrokTokenStatus.AVAILABLE, usage = usage) }
            state.accounts.firstOrNull { it.id == account.id } ?: account.copy(usage = usage)
        }
    }

    private fun Request.Builder.grokBillingHeaders(account: GrokAccount): Request.Builder {
        return addHeader("Authorization", "Bearer ${account.accessToken}")
            .addHeader("X-XAI-Token-Auth", "xai-grok-cli")
            .addHeader("Accept", "application/json")
    }

    private fun replaceAccount(
        accountId: String,
        transform: (GrokAccount) -> GrokAccount,
    ) {
        updateState(
            state.copy(
                accounts = state.accounts.map {
                    if (it.id == accountId) transform(it) else it
                }
            )
        )
    }

    private fun updateState(newState: GrokAccountState) {
        state = newState
        store.write(newState)
        _accounts.value = newState.accounts
    }

    companion object {
        private const val REFRESH_MARGIN_MS = 30_000L
        // Grok subscription usage lives on the CLI billing proxy (same surface the Grok CLI uses),
        // not on api.x.ai. The credits format returns the shared weekly pool.
        private const val CREDITS_URL = "https://cli-chat-proxy.grok.com/v1/billing?format=credits"
        private const val SETTINGS_URL = "https://cli-chat-proxy.grok.com/v1/settings"
    }
}

/**
 * Internal marker for "the refresh token itself was rejected"
 * (401/invalid_grant): ensureFreshDoubleChecked marks the account INVALID under a short lock
 * before rethrowing this.
 */
internal class GrokRefreshAuthException(message: String) : Exception(message)

internal fun isGrokRefreshAuthenticationFailure(
    statusCode: Int,
    responseBody: String,
    json: Json,
): Boolean {
    if (statusCode == 401) return true
    if (statusCode != 400) return false
    val errorCode = runCatching {
        json.parseToJsonElement(responseBody).jsonObject["error"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return errorCode == "invalid_grant" || errorCode == "invalid_token"
}

internal fun selectGrokAccountIndex(
    accounts: List<GrokAccount>,
    startIndex: Int,
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        if (accounts[index].isAvailable()) return index
    }
    return null
}
