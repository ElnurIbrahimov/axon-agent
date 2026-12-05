package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.forge.ForgeApplier
import me.rerere.rikkahub.data.forge.ForgeProposal
import me.rerere.rikkahub.data.forge.ForgeStore
import me.rerere.rikkahub.service.ForgeWorker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.skills.CatalogEntry
import me.rerere.rikkahub.skills.CatalogInstallMarker
import me.rerere.rikkahub.skills.RemoteSkillCatalogFetcher
import me.rerere.rikkahub.skills.catalogUpdateAvailable
import me.rerere.rikkahub.skills.parseCatalogInstallMarker
import me.rerere.rikkahub.skills.SkillCatalog
import me.rerere.rikkahub.skills.SkillGitHubImporter
import me.rerere.rikkahub.skills.SkillUrlImporter
import me.rerere.rikkahub.skills.SkillZipError
import me.rerere.rikkahub.skills.SkillZipImporter
import me.rerere.rikkahub.skills.loadCatalogFromAssets
import me.rerere.rikkahub.skills.isValidSkillName
import java.util.LinkedHashMap
import java.io.File
import java.nio.file.Files
import kotlin.collections.iterator

class SkillsVM(
    private val context: Context,
    private val skillManager: SkillManager,
    private val urlImporter: SkillUrlImporter,
    private val settingsStore: SettingsStore,
    private val remoteCatalogFetcher: RemoteSkillCatalogFetcher,
    private val forgeEngine: me.rerere.rikkahub.data.forge.ForgeEngine,
    private val appScope: me.rerere.rikkahub.AppScope,
) : ViewModel() {

    companion object {
        private const val TAG = "SkillsVM"
        private const val MAX_MD_BYTES = 1L * 1024 * 1024 // 1 MB cap on local .md
    }
    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    /**
     * Phase 19D — flow-derived snapshot of currently-installed skill names. The catalog
     * sheet observes this so the "Install" / "Installed" button state stays in sync as
     * the user (or LLM) installs / deletes skills.
     */
    val installedSkillNames = _skills
        .map { list -> list.mapTo(mutableSetOf()) { it.name } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Phase 19D — bundled catalog. Loaded lazily on first access. */
    val catalog: SkillCatalog by lazy { loadCatalogFromAssets(context) }

    /**
     * Wire-up round - the catalog the sheet actually shows: the remote JSON when a URL is
     * configured (falling back to bundled with a quiet note on failure), else bundled.
     * [updates] names installed skills whose catalog entry moved on.
     */
    data class CatalogState(
        val catalog: SkillCatalog,
        val remoteUrl: String? = null,
        val note: String? = null,
        val updates: Set<String> = emptySet(),
    )

    private val _catalogState = MutableStateFlow<CatalogState?>(null)
    val catalogState = _catalogState.asStateFlow()

    // ---------- Forge round - skill foundry ----------
    // Declared BEFORE init on purpose: refreshForge() is launched from the init block on
    // Dispatchers.IO, and a coroutine body must never observe these fields before their
    // initializers ran (a post-init declaration races the dispatch and NPEs).

    private val _forgeEnabled = MutableStateFlow(false)
    val forgeEnabled = _forgeEnabled.asStateFlow()

    private val _forgeProposals = MutableStateFlow<List<ForgeProposal>>(emptyList())
    val forgeProposals = _forgeProposals.asStateFlow()

    private val _forgeLastRunAtMs = MutableStateFlow(0L)
    val forgeLastRunAtMs = _forgeLastRunAtMs.asStateFlow()

    init {
        loadSkills()
        refreshCatalog()
        refreshForge()
    }

    fun refreshForge() {
        viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.value
            _forgeEnabled.value = settings.forgeEnabled
            _forgeLastRunAtMs.value = settings.forgeLastRunAtMs
            _forgeProposals.value = ForgeStore.listPending(context)
            _skillChecks.value = skillCheckRows()
        }
    }

    /** One installed skill on the foundry's check list. */
    data class SkillCheckRow(
        val name: String,
        val version: Int,
        /** "4/5" from the last check; null when never checked. */
        val score: String?,
        val canRollBack: Boolean,
        val checking: Boolean,
    )

    private val _skillChecks = MutableStateFlow<List<SkillCheckRow>>(emptyList())
    val skillChecks = _skillChecks.asStateFlow()
    private val checking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun skillCheckRows(): List<SkillCheckRow> = skillManager.listSkills()
        .filterNot { it.autoLoad }
        .map { skill ->
            val eval = java.io.File(skill.skillDir, me.rerere.rikkahub.data.forge.ForgeEngine.EVAL_FILE)
                .takeIf { it.isFile }?.readText()?.let { me.rerere.rikkahub.data.forge.decodeScorecard(it) }
            SkillCheckRow(
                name = skill.name,
                version = me.rerere.rikkahub.data.forge.ForgeVersions.currentVersion(skillManager, skill.name),
                score = eval?.label,
                canRollBack = me.rerere.rikkahub.data.forge.ForgeVersions.saved(skillManager, skill.name).isNotEmpty(),
                checking = skill.name in checking,
            )
        }

    /**
     * The eval gate for any skill, imported ones included: a suite is drafted when it has
     * none, every case runs and is scored. Minutes of work, so it outlives the page.
     */
    fun checkSkill(name: String) {
        if (!checking.add(name)) return
        _skillChecks.value = skillCheckRows()
        appScope.launch(Dispatchers.IO) {
            try {
                forgeEngine.evaluateSkill(name)
            } finally {
                checking.remove(name)
                _skillChecks.value = skillCheckRows()
            }
        }
    }

    /** Puts the previous version of [name] back. */
    fun rollBackSkill(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            me.rerere.rikkahub.data.forge.ForgeVersions.rollback(skillManager, name)
            loadSkills()
            refreshForge()
        }
    }

    fun setForgeEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(forgeEnabled = enabled) }
            if (enabled) ForgeWorker.schedule(context) else ForgeWorker.cancel(context)
            _forgeEnabled.value = enabled
        }
    }

    /** Manual pass: runs regardless of the toggle (explicit user intent). */
    fun runForgeNow() {
        ForgeWorker.enqueueNow(context)
    }

    /** Non-null while a replace-conflict confirmation is open. */
    private val _forgeReplaceConfirm = MutableStateFlow<ForgeProposal?>(null)
    val forgeReplaceConfirm = _forgeReplaceConfirm.asStateFlow()

    fun approveForge(proposal: ForgeProposal, replaceExisting: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = ForgeApplier.approve(
                filesRoot = context.filesDir,
                skillManager = skillManager,
                proposal = proposal,
                decidedAtMs = System.currentTimeMillis(),
                replaceExisting = replaceExisting,
            )
            when (outcome) {
                ForgeApplier.ApproveOutcome.INSTALLED,
                ForgeApplier.ApproveOutcome.INSTALLED_REPLACING,
                -> loadSkills()
                // A live skill under the same name: ask before clobbering
                // (the displaced bundle is backed up under skills/.backup/ on confirm).
                ForgeApplier.ApproveOutcome.NEEDS_REPLACE_CONFIRMATION ->
                    _forgeReplaceConfirm.value = proposal
                ForgeApplier.ApproveOutcome.FAILED -> Unit
            }
            refreshForge()
        }
    }

    /** "Replace" from the conflict dialog. */
    fun confirmReplaceForge() {
        val proposal = _forgeReplaceConfirm.value ?: return
        _forgeReplaceConfirm.value = null
        approveForge(proposal, replaceExisting = true)
    }

    fun dismissReplaceForge() {
        _forgeReplaceConfirm.value = null
    }

    fun rejectForge(proposal: ForgeProposal) {
        viewModelScope.launch(Dispatchers.IO) {
            ForgeApplier.reject(
                filesRoot = context.filesDir,
                proposal = proposal,
                decidedAtMs = System.currentTimeMillis(),
            )
            refreshForge()
        }
    }

    fun refreshCatalog() {
        viewModelScope.launch(Dispatchers.IO) {
            _catalogState.value = resolveCatalogState()
        }
    }

    fun setCatalogUrl(url: String) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(skillsCatalogUrl = url.trim()) }
            _catalogState.value = resolveCatalogState()
        }
    }

    private suspend fun resolveCatalogState(): CatalogState {
        val url = settingsStore.settingsFlow.value.skillsCatalogUrl.trim()
        val installed = skillManager.listSkills()
        val resolved = if (url.isBlank()) {
            CatalogState(catalog = loadCatalogFromAssets(context))
        } else {
            remoteCatalogFetcher.fetch(url).fold(
                onSuccess = { remote -> CatalogState(catalog = remote, remoteUrl = url) },
                onFailure = { error ->
                    Log.w(TAG, "remote catalog fetch failed; using bundled catalog", error)
                    CatalogState(catalog = loadCatalogFromAssets(context), note = "remote_fetch_failed")
                },
            )
        }
        return resolved.copy(updates = catalogUpdatesFor(resolved.catalog, installed))
    }

    /** Wire-up round - names whose installed copy is older than the current catalog entry. */
    private fun catalogUpdatesFor(catalog: SkillCatalog, installed: List<SkillMetadata>): Set<String> {
        val installedNames = installed.mapTo(mutableSetOf()) { it.name }
        return catalog.skills.mapNotNull { entry ->
            if (entry.name !in installedNames) return@mapNotNull null
            val marker = skillManager.readCatalogMeta(entry.name)?.let { parseCatalogInstallMarker(it) }
            if (catalogUpdateAvailable(entry.updatedAt, marker, catalog.version)) entry.name else null
        }.toSet()
    }

    private fun loadSkills() {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    fun saveSkill(name: String, content: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = skillManager.saveSkill(name, content)
            _skills.value = skillManager.listSkills()
            withContext(Dispatchers.Main) {
                onResult(result != null)
            }
        }
    }

    fun deleteSkill(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            skillManager.deleteSkill(name)
            _skills.value = skillManager.listSkills()
        }
    }

    fun getSkillsDir() = skillManager.getSkillsDir()

    fun importSkillFromGitHub(repoUrl: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            // The folder walker is shared with the agent's skill_install_from_url.
            when (val result = SkillGitHubImporter(skillManager).install(repoUrl)) {
                is SkillGitHubImporter.Result.Ok -> {
                    _skills.value = skillManager.listSkills()
                    withContext(Dispatchers.Main) { onResult(true, result.name) }
                }
                is SkillGitHubImporter.Result.Err -> withContext(Dispatchers.Main) { onResult(false, result.message) }
            }
        }
    }

    /**
     * Phase 19C — install a skill from a local file picked via SAF (`OpenDocument`).
     *
     * Accepts:
     *  - `.md` / `.markdown` (or `text/markdown` MIME): read up to [MAX_MD_BYTES] of UTF-8
     *    text, then run through [SkillUrlImporter.importFromText] (same format detection
     *    + HTML guard + transcoder pipeline as the GitHub URL path).
     *  - `.zip` (or `application/zip` MIME): extract via [SkillZipImporter] to a temp dir
     *    inside the app's cache, locate the SKILL.md, copy every file inside that root
     *    into the SkillManager via [SkillManager.saveSkillFilesAtomically].
     *
     * On failure, [onResult] receives `false` + a localised-string-key (`skill_import_*`)
     * the UI looks up via stringResource. On success, [onResult] receives `true` + the
     * installed skill's name.
     */
    fun importFromLocalFile(uri: Uri, onResult: (success: Boolean, message: String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val type = detectFileType(uri)
            try {
                val outcome: Pair<Boolean, String> = when (type) {
                    LocalFileType.Markdown -> importLocalMarkdown(uri)
                    LocalFileType.Zip -> importLocalZip(uri)
                    LocalFileType.Unsupported -> false to "skill_import_unsupported_file_type"
                }
                _skills.value = skillManager.listSkills()
                withContext(Dispatchers.Main) { onResult(outcome.first, outcome.second) }
            } catch (t: Throwable) {
                Log.w(TAG, "importFromLocalFile failed for $uri", t)
                withContext(Dispatchers.Main) {
                    onResult(false, t.message ?: "skill_import_unsupported_file_type")
                }
            }
        }
    }

    /**
     * Phase 19D — install a skill from a [CatalogEntry].
     *
     * If the entry is `is_bundled = true`, this restores it via
     * [SkillManager.reinstallBundledSkill] (a no-op when the skill was already seeded and
     * never deleted) and we return success immediately so the UI flips its row to
     * "Installed". Otherwise [CatalogEntry.sourceUrl] is fetched
     * via [SkillUrlImporter.importFromUrl] under a 30-second hard timeout — same surface
     * as the existing GitHub-URL import path, including HTML guard + format detector.
     */
    fun installFromCatalog(entry: CatalogEntry, onResult: (success: Boolean, message: String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (entry.isBundled) {
                // #84: the skill may have been on disk already, or the user deleted it and
                // this tap is a deliberate reinstall — reinstallBundledSkill() clears any
                // deletion record and reseeds, and is a no-op when there was nothing to clear.
                skillManager.reinstallBundledSkill(entry.name)
                _skills.value = skillManager.listSkills()
                withContext(Dispatchers.Main) { onResult(true, entry.name) }
                return@launch
            }
            val url = entry.sourceUrl
            if (url.isNullOrBlank()) {
                withContext(Dispatchers.Main) { onResult(false, "skill_catalog_install_failed") }
                return@launch
            }
            val result = withTimeoutOrNull(30_000) {
                urlImporter.importFromUrl(
                    url = url,
                    origin = CatalogInstallMarker(
                        catalogVersion = _catalogState.value?.catalog?.version ?: catalog.version,
                        updatedAt = entry.updatedAt,
                        sourceUrl = url,
                        installedAtEpochMs = System.currentTimeMillis(),
                    ),
                )
            }
            val (ok, msg) = when (result) {
                null -> false to "skill_catalog_install_failed"
                is SkillUrlImporter.Result.Ok -> true to result.metadata.name
                is SkillUrlImporter.Result.Err -> false to result.detail
            }
            _skills.value = skillManager.listSkills()
            withContext(Dispatchers.Main) { onResult(ok, msg) }
        }
    }

    private enum class LocalFileType { Markdown, Zip, Unsupported }

    private fun detectFileType(uri: Uri): LocalFileType {
        val mime = context.contentResolver.getType(uri)?.lowercase()
        if (mime != null) {
            if (mime == "text/markdown" || mime == "text/x-markdown" || mime == "text/plain") {
                return LocalFileType.Markdown
            }
            if (mime == "application/zip" || mime == "application/x-zip-compressed") {
                return LocalFileType.Zip
            }
        }
        // Fall back to the displayed filename. Some pickers (e.g. Files by Google) don't
        // attach a MIME type for `.md` and surface it as `application/octet-stream`.
        val name = queryDisplayName(uri)?.lowercase().orEmpty()
        return when {
            name.endsWith(".md") || name.endsWith(".markdown") -> LocalFileType.Markdown
            name.endsWith(".zip") -> LocalFileType.Zip
            else -> LocalFileType.Unsupported
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf("_display_name"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun importLocalMarkdown(uri: Uri): Pair<Boolean, String> {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            // Read up to MAX_MD_BYTES + 1 to detect overflow without materialising the
            // whole stream blindly.
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_MD_BYTES) {
                    // Use the markdown-specific cap error, not the zip cap key.
                    return false to "skill_import_md_too_large"
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return false to "skill_import_unsupported_file_type"
        val text = bytes.toString(Charsets.UTF_8)
        if (text.isBlank()) {
            return false to "skill_import_empty_file"
        }
        val sourceLabel = queryDisplayName(uri) ?: "local_file"
        val result = urlImporter.importFromText(text, sourceLabel = sourceLabel)
        return when (result) {
            is SkillUrlImporter.Result.Ok -> true to result.metadata.name
            is SkillUrlImporter.Result.Err -> false to result.detail
        }
    }

    private fun importLocalZip(uri: Uri): Pair<Boolean, String> {
        // Extract into a uniquely-named temp dir under cache so we never collide with
        // another import-in-flight. We delete it on success or failure.
        val tempRoot = File(context.cacheDir, "skill-zip-import")
        tempRoot.mkdirs()
        val workDir = Files.createTempDirectory(tempRoot.toPath(), "extract-").toFile()
        try {
            val skillRoot = context.contentResolver.openInputStream(uri)?.use { input ->
                SkillZipImporter.extractZipToDir(input, workDir)
            } ?: return false to "skill_import_unsupported_file_type"
            if (skillRoot.isFailure) {
                val err = skillRoot.exceptionOrNull()
                val key = when (err) {
                    is SkillZipError.MissingSkillMd -> "skill_import_missing_skill_md"
                    is SkillZipError.PathTraversal -> "skill_import_path_traversal"
                    is SkillZipError.TooLarge -> "skill_import_zip_too_large"
                    else -> "skill_import_unsupported_file_type"
                }
                return false to key
            }
            return installExtractedZipSkill(skillRoot.getOrThrow(), skillManager::saveSkillFileBytesAtomically)
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }
}

/**
 * Installs the skill extracted to [rootDir] through [save]: (true, its name), or (false, a
 * `skill_import_*` key). Every refusal comes before [save], so an installed copy stays as it was.
 */
internal fun installExtractedZipSkill(
    rootDir: File,
    save: (name: String, files: Map<String, ByteArray>) -> Boolean,
): Pair<Boolean, String> {
    val skillMd = rootDir.resolve("SKILL.md").takeIf { it.exists() }
        ?: rootDir.listFiles()?.firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }
        ?: return false to "skill_import_missing_skill_md"
    val frontmatter = SkillFrontmatterParser.parse(skillMd.readText())
    val skillName = frontmatter["name"]?.takeIf { it.isNotBlank() }
        ?: return false to "skill_import_missing_skill_md"
    // Same name gate as every other install path.
    if (!isValidSkillName(skillName)) return false to "skill_import_invalid_name"
    // A skill without a description never lists, so it would replace the old copy and vanish.
    if (frontmatter["description"].isNullOrBlank()) return false to "skill_import_missing_description"
    // Collect every file into a relativePath -> bytes map, then atomic-save.
    // Bytes, not text: zip skills shipping images were corrupted.
    val files = LinkedHashMap<String, ByteArray>()
    rootDir.walkTopDown().filter { it.isFile }.forEach { f ->
        val rel = f.relativeTo(rootDir).path.replace(File.separatorChar, '/')
        files[rel] = f.readBytes()
    }
    return if (save(skillName, files)) true to skillName else false to "skill_import_unsupported_file_type"
}
