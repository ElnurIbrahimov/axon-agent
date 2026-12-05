package me.rerere.rikkahub.ui.pages.setting.email

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.email.EmailAccountInfo
import me.rerere.rikkahub.data.email.EmailAccountStore
import me.rerere.rikkahub.data.email.EmailFailure
import me.rerere.rikkahub.data.email.EmailReader
import me.rerere.rikkahub.data.email.EmailSaveResult
import me.rerere.rikkahub.data.email.EmailSecurity
import me.rerere.rikkahub.data.email.classifyEmailFailure

/**
 * One tap fills the server for the common providers; he types his address and app password.
 * No Outlook: Outlook.com and Microsoft 365 take only Microsoft's own sign-in (OAuth) over IMAP
 * since 16 September 2024, so an app password is refused there.
 */
enum class EmailPreset(val host: String, val port: Int, val security: EmailSecurity) {
    GMAIL("imap.gmail.com", 993, EmailSecurity.TLS),
    YANDEX("imap.yandex.com", 993, EmailSecurity.TLS),
}

/** What "Test connection" found. */
sealed interface EmailTestResult {
    data class Ok(val messages: Int) : EmailTestResult
    data class Failed(val failure: EmailFailure) : EmailTestResult
    data object NoAccount : EmailTestResult
}

/** Settings › Email. The page holds the account's public fields; the password goes straight to the store. */
class EmailAccountVM(private val store: EmailAccountStore) : ViewModel() {

    private val _account = MutableStateFlow<EmailAccountInfo?>(null)
    val account: StateFlow<EmailAccountInfo?> = _account.asStateFlow()

    init {
        viewModelScope.launch { refresh() }
    }

    /**
     * An empty [password] keeps the saved one when an account is already saved for the same host,
     * port and user; for a new one the store asks for it again (PASSWORD_AGAIN).
     */
    suspend fun save(host: String, portText: String, security: EmailSecurity, user: String, password: String): EmailSaveResult =
        withContext(Dispatchers.IO) {
            val port = portText.trim().toIntOrNull() ?: return@withContext EmailSaveResult.BAD_PORT
            val keep = password.isEmpty() && store.info() != null
            val result = store.save(host, port, security, user, password.takeUnless { keep })
            refresh()
            result
        }

    /** Logs in with the saved account, opens the inbox read-only and counts its messages. */
    suspend fun test(): EmailTestResult = withContext(Dispatchers.IO) {
        val account = store.account() ?: return@withContext EmailTestResult.NoAccount
        try {
            EmailTestResult.Ok(EmailReader.forAccount(account).count())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EmailTestResult.Failed(classifyEmailFailure(e))
        }
    }

    suspend fun delete() = withContext(Dispatchers.IO) {
        store.delete()
        refresh()
    }

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        _account.value = store.info()
    }
}
