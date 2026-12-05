package me.rerere.rikkahub.ui.pages.setting.sshhosts

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.SshSecretField
import me.rerere.rikkahub.data.repository.SshSecretsUnavailableException

private const val TAG = "SshHostsVM"

/** One saved host as the page shows it: secrets only as "set" / "not set". */
data class SshHostRow(
    val name: String,
    val host: String,
    val port: Int,
    val user: String,
    val hasPassword: Boolean,
    val hasPrivateKey: Boolean,
    val hasPassphrase: Boolean,
)

data class SshHostsState(
    val hosts: List<SshHostRow> = emptyList(),
    val loading: Boolean = true,
)

/**
 * The add/edit form. [originalName] is null for a new host. An empty secret field keeps the
 * saved secret on edit; a `clear…` flag removes it.
 */
data class SshHostDraft(
    val originalName: String? = null,
    val name: String = "",
    val host: String = "",
    val port: String = "22",
    val user: String = "",
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val clearPassword: Boolean = false,
    val clearPrivateKey: Boolean = false,
    val clearPassphrase: Boolean = false,
) {
    // The form holds typed secrets; never print them.
    override fun toString(): String = "SshHostDraft(originalName=$originalName, name=$name, host=$host, port=$port, user=$user)"
}

enum class SshHostSaveError { NAME_REQUIRED, HOST_REQUIRED, USER_REQUIRED, BAD_PORT, NAME_TAKEN, STORE_UNAVAILABLE }

/**
 * Settings › SSH hosts. Passwords and keys are typed here, sealed by [SshHostRepository], and
 * never reach the chat; the model only ever names a saved host.
 */
class SshHostsVM(private val repo: SshHostRepository) : ViewModel() {

    private val _state = MutableStateFlow(SshHostsState())
    val state: StateFlow<SshHostsState> = _state.asStateFlow()

    init {
        viewModelScope.launch { refresh() }
    }

    /** Saves [draft]; null on success, else why nothing was saved. */
    suspend fun save(draft: SshHostDraft): SshHostSaveError? = withContext(Dispatchers.IO) {
        val name = draft.name.trim()
        val host = draft.host.trim()
        val user = draft.user.trim()
        if (name.isEmpty()) return@withContext SshHostSaveError.NAME_REQUIRED
        if (host.isEmpty()) return@withContext SshHostSaveError.HOST_REQUIRED
        if (user.isEmpty()) return@withContext SshHostSaveError.USER_REQUIRED
        val port = draft.port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: return@withContext SshHostSaveError.BAD_PORT
        // The saved secrets this edit keeps: a field left empty and not removed.
        val kept = buildSet {
            if (draft.password.isBlank() && !draft.clearPassword) add(SshSecretField.PASSWORD)
            if (draft.privateKey.isBlank() && !draft.clearPrivateKey) add(SshSecretField.PRIVATE_KEY)
            if (draft.passphrase.isBlank() && !draft.clearPassphrase) add(SshSecretField.PASSPHRASE)
        }
        val original = try {
            draft.originalName?.let { repo.getForEdit(it, kept) }
        } catch (e: SshSecretsUnavailableException) {
            // Saving now would write a kept secret it can't open back as empty.
            Log.w(TAG, "SSH host not saved: its saved secrets can't be opened right now", e)
            return@withContext SshHostSaveError.STORE_UNAVAILABLE
        }
        if (name != draft.originalName && repo.getByName(name) != null) {
            return@withContext SshHostSaveError.NAME_TAKEN
        }
        val entity = SshHostEntity(
            name = name,
            host = host,
            port = port,
            user = user,
            password = secret(draft.password, draft.clearPassword, original?.password),
            privateKey = secret(draft.privateKey, draft.clearPrivateKey, original?.privateKey),
            passphrase = secret(draft.passphrase, draft.clearPassphrase, original?.passphrase),
            createdAtMs = original?.createdAtMs ?: System.currentTimeMillis(),
        )
        try {
            repo.upsert(entity)
        } catch (e: Exception) {
            // Sealing failed (Keystore unavailable): nothing is stored in the clear.
            Log.w(TAG, "SSH host not saved: the secrets could not be sealed", e)
            return@withContext SshHostSaveError.STORE_UNAVAILABLE
        }
        if (original != null && original.name != name) repo.deleteByName(original.name)
        refresh()
        null
    }

    suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        repo.deleteByName(name)
        refresh()
    }

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        _state.value = SshHostsState(hosts = repo.getAll().map { it.toRow() }, loading = false)
    }

    /** A newly typed secret wins over a Remove tapped before it; an empty field keeps the saved one. */
    private fun secret(typed: String, clear: Boolean, saved: String?): String? = when {
        typed.isNotBlank() -> typed
        clear -> null
        else -> saved
    }

    private fun SshHostEntity.toRow() = SshHostRow(
        name = name,
        host = host,
        port = port,
        user = user,
        hasPassword = !password.isNullOrBlank(),
        hasPrivateKey = !privateKey.isNullOrBlank(),
        hasPassphrase = !passphrase.isNullOrBlank(),
    )
}
