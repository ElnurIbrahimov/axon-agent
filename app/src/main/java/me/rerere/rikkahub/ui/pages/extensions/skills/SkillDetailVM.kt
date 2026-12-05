package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.skills.js.SkillSecretsStore
import java.io.File

data class SkillFile(
    val file: File,
    val relativePath: String,
)

sealed class SkillFileNode {
    data class FileNode(val skillFile: SkillFile) : SkillFileNode()
    data class DirNode(
        val name: String,
        val relativePath: String,
        val children: List<SkillFileNode>,
    ) : SkillFileNode()
}

class SkillDetailVM(
    private val context: Context,
    private val skillManager: SkillManager,
    private val secretsStore: SkillSecretsStore,
) : ViewModel() {

    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()

    // Names of the secrets stored for THIS skill. Values are write-only:
    // the store is the only reader (run_js via secret_key); the UI never round-trips them.
    private val _secretNames = MutableStateFlow<List<String>>(emptyList())
    val secretNames = _secretNames.asStateFlow()

    private var skillName = ""

    fun init(name: String) {
        if (skillName == name) return
        skillName = name
        loadFiles()
        loadSecrets()
    }

    fun loadFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = skillManager.getSkillDir(skillName) ?: return@launch
            _tree.value = buildTree(dir, dir)
        }
    }

    private fun buildTree(root: File, dir: File): List<SkillFileNode> {
        val items = dir.listFiles()?.toList() ?: return emptyList()
        val files = items
            .filter { it.isFile }
            .sortedWith(compareBy({ it.name != "SKILL.md" }, { it.name }))
            .map { f -> SkillFileNode.FileNode(SkillFile(f, f.relativeTo(root).path)) }
        val dirs = items
            .filter { it.isDirectory }
            .sortedBy { it.name }
            .map { d -> SkillFileNode.DirNode(d.name, d.relativeTo(root).path, buildTree(root, d)) }
        return dirs + files
    }

    fun readFile(skillFile: SkillFile): String = skillFile.file.readText()

    // Returns null on success, error message on failure
    fun saveFile(relativePath: String, content: String, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (relativePath == "SKILL.md") {
                val name = SkillFrontmatterParser.parse(content)["name"]
                if (name != skillName) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skill_detail_name_immutable, skillName))
                    }
                    return@launch
                }
            }
            val success = skillManager.saveSkillFile(skillName, relativePath, content)
            loadFiles()
            withContext(Dispatchers.Main) {
                onResult(if (success) null else context.getString(R.string.skill_detail_save_failed))
            }
        }
    }

    fun deleteFile(skillFile: SkillFile, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val success = skillManager.deleteSkillFile(skillName, skillFile.relativePath)
            if (success) loadFiles()
            withContext(Dispatchers.Main) { onResult(success) }
        }
    }

    /** Refresh the stored secret names for this skill. */
    fun loadSecrets() {
        if (skillName.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { refreshSecretNames() }
    }

    /** Store (or overwrite) one secret; null = success, else an error. */
    fun setSecret(name: String, value: String, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_secrets_name_required))
                }
                return@launch
            }
            // A refused write must not look like a saved secret.
            if (!secretsStore.set(skillName, trimmed, value)) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_secrets_store_unavailable))
                }
                return@launch
            }
            refreshSecretNames()
            withContext(Dispatchers.Main) { onResult(null) }
        }
    }

    /** Drop a stored secret. */
    fun removeSecret(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            secretsStore.remove(skillName, name)
            refreshSecretNames()
        }
    }

    private fun refreshSecretNames() {
        _secretNames.value = secretsStore.list()
            .filter { it.first == skillName }
            .map { it.second }
            .sorted()
    }
}
