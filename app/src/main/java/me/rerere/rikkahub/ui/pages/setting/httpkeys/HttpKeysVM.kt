package me.rerere.rikkahub.ui.pages.setting.httpkeys

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo
import me.rerere.rikkahub.data.datastore.secure.HttpKeySaveResult
import me.rerere.rikkahub.data.datastore.secure.HttpKeyStore

/** Settings › Keys. The page only ever holds names and hosts; a value goes straight to the store. */
class HttpKeysVM(private val store: HttpKeyStore) : ViewModel() {

    private val _keys = MutableStateFlow<List<HttpKeyInfo>>(emptyList())
    val keys: StateFlow<List<HttpKeyInfo>> = _keys.asStateFlow()

    init {
        viewModelScope.launch { refresh() }
    }

    /**
     * [hostsText] is one host per line or comma-separated. On an edit, an empty [value] keeps the
     * saved one; adding under a name already saved is refused (NAME_TAKEN), as on the SSH page.
     */
    suspend fun save(name: String, value: String, hostsText: String, editing: Boolean): HttpKeySaveResult =
        withContext(Dispatchers.IO) {
            val result = store.save(name.trim(), value.takeUnless { editing && it.isEmpty() }, hostsOf(hostsText), isNew = !editing)
            refresh()
            result
        }

    /** The first `*.x` in [hostsText] too broad to bind a key to, for the BROAD_WILDCARD message. */
    fun broadWildcardIn(hostsText: String): String? = hostsOf(hostsText).firstNotNullOfOrNull { HttpKeyStore.broadWildcard(it) }

    private fun hostsOf(hostsText: String): List<String> = hostsText.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        store.delete(name)
        refresh()
    }

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        _keys.value = store.list()
    }
}
