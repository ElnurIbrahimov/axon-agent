package me.rerere.rikkahub.data.codex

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

class CodexAccountRepository internal constructor(
    private val store: CodexStateStore,
    private val client: OkHttpClient,
    private val json: Json,
) {
    private val mutex = Mutex()
    private val refreshLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    /** Token calls get their own short limit: every request start can wait on one. */
    private val refreshClient by lazy {
        client.newBuilder().callTimeout(REFRESH_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS).build()
    }
    private var state = store.read().let { stored ->
        stored.copy(
            accounts = stored.accounts.map { account ->
                if (
                    account.tokenStatus != CodexTokenStatus.INVALID &&
                    account.expiresAt <= System.currentTimeMillis()
                ) {
                    account.copy(tokenStatus = CodexTokenStatus.EXPIRED)
                } else {
                    account
                }
            }
        )
    }
    private val _accounts = MutableStateFlow(state.accounts)
    val accounts: StateFlow<List<CodexAccount>> = _accounts.asStateFlow()

    suspend fun saveLogin(tokenJson: String): CodexAccount = mutex.withLock {
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val identity = parseCodexIdentity(
            idToken = token["id_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing ID token"),
            json = json,
        )
        val now = System.currentTimeMillis()
        val existing = state.accounts.firstOrNull {
            it.chatgptAccountId == identity.accountId &&
                if (it.userId.isNotBlank() && identity.userId.isNotBlank()) {
                    it.userId == identity.userId
                } else {
                    it.email == identity.email
                }
        }
        val account = CodexAccount(
            id = existing?.id ?: "${identity.userId.ifBlank { identity.email }}:${identity.accountId}",
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            chatgptAccountId = identity.accountId,
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: existing?.refreshToken
                ?: error("Missing refresh token"),
            expiresAt = now + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            enabled = existing?.enabled ?: true,
            tokenStatus = CodexTokenStatus.AVAILABLE,
            usage = existing?.usage,
        )
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == account.id } + account
            )
        )
        account
    }

    /**
     * Which account each conversation last used (bounded, in memory). Every step of an agent turn
     * is a new request; round-robin handed each step a different ChatGPT account, so the prompt
     * cache (per account) never hit. A conversation keeps its account while it is available.
     */
    private val affinity = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 64
    }

    suspend fun acquireAccount(affinityKey: String? = null): CodexAccount {
        if (state.accounts.isEmpty()) error("No Codex account is signed in")
        if (affinityKey != null) {
            val sticky = mutex.withLock {
                affinity[affinityKey]?.let { id -> state.accounts.firstOrNull { it.id == id } }
            }
            if (sticky != null && sticky.isAvailable()) {
                val fresh = runCatching { ensureFresh(sticky) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                if (fresh != null) return fresh
            }
        }
        return acquireRoundRobin().also { chosen ->
            if (affinityKey != null) mutex.withLock { affinity[affinityKey] = chosen.id }
        }
    }

    private suspend fun acquireRoundRobin(): CodexAccount {
        // Remember WHY the last refresh failed so the terminal error names
        // the real cause instead of a misleading "no account".
        var lastRefreshError: Throwable? = null
        repeat(state.accounts.size) {
            // The account is picked under the lock; the refresh runs outside it, so a slow token
            // endpoint for one account does not hold up requests that can use another.
            val candidate = mutex.withLock {
                val index = selectCodexAccountIndex(
                    accounts = state.accounts,
                    startIndex = state.nextAccountIndex,
                ) ?: error("No available Codex account")
                // Memory only: writing the encrypted credential file on every model request cost a
                // disk write per call. A restart starting the rotation over is harmless.
                state = state.copy(nextAccountIndex = (index + 1) % state.accounts.size)
                state.accounts[index]
            }
            if (!candidate.isAvailable()) return@repeat
            val fresh = runCatching { ensureFresh(candidate) }
                .onFailure {
                    // Stop pressed during the refresh: a stop, not "no account" after trying the next one.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    lastRefreshError = it
                }
                .getOrNull() ?: return@repeat
            return fresh
        }
        error("No available Codex account" + (lastRefreshError?.let { " (last refresh failed: ${it.message})" } ?: ""))
    }

    /**
     * A request with [account]'s access token came back 401. Access tokens can be refused before
     * they expire, so refresh once: returns the account with a new token, or null when the
     * refresh failed (a refused refresh token makes the account INVALID).
     */
    suspend fun refreshAfterUnauthorized(account: CodexAccount): CodexAccount? =
        runCatching { ensureFresh(account, force = true) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull()

    suspend fun updateUsage(accountId: String, usage: CodexUsageSnapshot) = mutex.withLock {
        replaceAccount(accountId) { it.copy(usage = usage) }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    suspend fun markInvalid(accountId: String) = mutex.withLock {
        replaceAccount(accountId) { it.copy(tokenStatus = CodexTokenStatus.INVALID) }
    }

    suspend fun delete(accountId: String) = mutex.withLock {
        updateState(
            state.copy(
                accounts = state.accounts.filterNot { it.id == accountId },
                nextAccountIndex = 0,
            )
        )
    }

    suspend fun refreshAccount(accountId: String): CodexAccount {
        val account = mutex.withLock { state.accounts.firstOrNull { it.id == accountId } }
            ?: error("Codex account not found")
        val fresh = ensureFresh(account)
        return fetchUsage(fresh)
    }

    suspend fun refreshAll() {
        accounts.value.forEach { account ->
            runCatching { refreshAccount(account.id) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    /**
     * Refresh [account]'s token when it is about to expire (or [force]). Runs outside [mutex], one
     * refresh per account at a time: a caller that waited takes the token another refresh stored
     * meanwhile instead of spending the refresh token again.
     */
    private suspend fun ensureFresh(
        account: CodexAccount,
        force: Boolean = false,
    ): CodexAccount {
        if (!force && account.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS) {
            return account
        }
        return refreshLocks.getOrPut(account.id) { Mutex() }.withLock {
            val current = mutex.withLock { state.accounts.firstOrNull { it.id == account.id } } ?: account
            if (
                current.accessToken != account.accessToken &&
                current.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS
            ) {
                current
            } else {
                refreshNetwork(current)
            }
        }
    }

    // NonCancellable from the request through the write: the token endpoint may rotate the
    // refresh token as soon as it answers, so a refresh cancelled in between lost it for good.
    private suspend fun refreshNetwork(account: CodexAccount): CodexAccount = withContext(kotlinx.coroutines.NonCancellable) {
        val response = withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", CodexOAuthManager.CLIENT_ID)
                .add("refresh_token", account.refreshToken)
                .add("scope", CodexOAuthManager.REFRESH_SCOPES)
                .build()
            refreshClient.newCall(
                Request.Builder()
                    .url(CodexOAuthManager.TOKEN_URL)
                    .post(body)
                    .build()
            ).await()
        }
        val responseBody = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        if (!response.isSuccessful) {
            if (isCodexRefreshAuthenticationFailure(response.code, responseBody, json)) {
                mutex.withLock { replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.INVALID) } }
            }
            error("Token refresh failed: ${response.code}")
        }
        val token = json.parseToJsonElement(responseBody).jsonObject
        val updated = account.copy(
            accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("Missing refreshed access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull
                ?: account.refreshToken,
            expiresAt = System.currentTimeMillis() + (
                token["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
                ) * 1000,
            tokenStatus = CodexTokenStatus.AVAILABLE,
        )
        // P12: only the token fields; an enable/disable made during the refresh stays.
        mutex.withLock {
            replaceAccount(account.id) {
                it.copy(
                    accessToken = updated.accessToken,
                    refreshToken = updated.refreshToken,
                    expiresAt = updated.expiresAt,
                    tokenStatus = updated.tokenStatus,
                )
            }
            state.accounts.firstOrNull { it.id == account.id } ?: updated
        }
    }

    private suspend fun fetchUsage(account: CodexAccount): CodexAccount {
        val response = withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder()
                    .url("$CODEX_BASE_URL/wham/usage")
                    .codexHeaders(account)
                    .get()
                    .build()
            ).await()
        }
        if (!response.isSuccessful) {
            if (response.code == 401) {
                mutex.withLock { replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.INVALID) } }
            }
            error("Failed to fetch Codex usage: ${response.code}")
        }
        val usage = parseCodexUsage(json.parseToJsonElement(me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.LIST_BYTES)).jsonObject)
        // Only the usage fields are written: the `account` snapshot taken before this call could
        // put back a token another request had just refreshed.
        return mutex.withLock {
            replaceAccount(account.id) { it.copy(tokenStatus = CodexTokenStatus.AVAILABLE, usage = usage) }
            state.accounts.firstOrNull { it.id == account.id } ?: account.copy(usage = usage)
        }
    }

    private fun Request.Builder.codexHeaders(account: CodexAccount): Request.Builder {
        return addHeader("Authorization", "Bearer ${account.accessToken}")
            .addHeader("ChatGPT-Account-Id", account.chatgptAccountId)
            .addHeader("originator", "codex_cli_rs")
            .addHeader("Accept", "application/json")
    }

    private fun replaceAccount(
        accountId: String,
        transform: (CodexAccount) -> CodexAccount,
    ) {
        updateState(
            state.copy(
                accounts = state.accounts.map {
                    if (it.id == accountId) transform(it) else it
                }
            )
        )
    }

    private fun updateState(newState: CodexAccountState) {
        state = newState
        store.write(newState)
        _accounts.value = newState.accounts
    }

    companion object {
        const val CODEX_BASE_URL = "https://chatgpt.com/backend-api"
        private const val REFRESH_MARGIN_MS = 30_000L
        private const val REFRESH_TIMEOUT_SECONDS = 20L
    }
}

internal fun isCodexRefreshAuthenticationFailure(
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

internal fun selectCodexAccountIndex(
    accounts: List<CodexAccount>,
    startIndex: Int,
    nowMillis: Long = System.currentTimeMillis(),
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        if (accounts[index].isAvailable(nowMillis)) return index
    }
    return null
}
