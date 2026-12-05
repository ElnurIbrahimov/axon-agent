package me.rerere.rikkahub.skills

import android.content.Context
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffect
import me.rerere.rikkahub.data.ai.tools.local.CaptureResult
import me.rerere.rikkahub.data.ai.tools.local.TERMUX_BIN
import me.rerere.rikkahub.data.ai.tools.local.TERMUX_HOME
import me.rerere.rikkahub.data.ai.tools.local.FileTransfer
import me.rerere.rikkahub.data.ai.tools.local.TermuxFiles
import me.rerere.rikkahub.data.ai.tools.local.readTermuxBytes
import me.rerere.rikkahub.data.ai.tools.local.scriptRunner
import me.rerere.rikkahub.data.ai.tools.local.writeTermuxBytes
import me.rerere.rikkahub.data.ai.tools.local.TermuxIntegration
import me.rerere.rikkahub.data.ai.tools.local.runCommandCapture
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.SkillManager

/**
 * Skills that live in Termux, and installed skills Termux can use.
 *
 * A skill is a folder: SKILL.md plus references and scripts it links to. Installing from a URL
 * or text brought only SKILL.md, so a skill whose instructions said "read references/x.md" or
 * "run scripts/y.sh" could do neither - the files stayed in a Termux checkout the app never saw
 * (use_skill can read a file inside the skill folder, if it is there). The import copies the
 * whole folder in; the export mirrors an installed skill into Termux so its scripts can run.
 */
internal object SkillTermuxBridge {
    const val MAX_FILES = 120
    const val MAX_FILE_BYTES = 200_000
    const val MAX_TOTAL_BYTES = 2_000_000

    const val MIRROR_ROOT = "$TERMUX_HOME/.rikkahub/skills"

    private val SKIP_DIRS = listOf(".git", "node_modules", "__pycache__", ".venv", "venv")

    /** `$1` folder. Prints `size<TAB>relative/path` per file, skipping VCS and dependency dirs. */
    val LIST_SCRIPT: String =
        "d=\"\$1\"; [ -d \"\$d\" ] || { echo rk_err=not_found; exit 3; }; " +
            "[ -f \"\$d/SKILL.md\" ] || { echo rk_err=no_skill_md; exit 3; }; cd \"\$d\" || exit 3; " +
            "find . \\( " + SKIP_DIRS.joinToString(" -o ") { "-name $it" } + " \\) -prune -o -type f -printf '%s\\t%P\\n'"

    /** `$1` mirror dir: start it empty. */
    const val RESET_SCRIPT = "rm -rf -- \"\$1\" && mkdir -p -- \"\$1\""

    /** `$@` files to mark executable. */
    const val CHMOD_SCRIPT = "chmod +x -- \"\$@\""

    private val SEED_SENTINELS = setOf(".seeded", ".core-bundled-hash")

    data class Listed(val path: String, val size: Long)

    data class Plan(val files: List<Listed>, val skipped: List<String>)

    /** Parse LIST_SCRIPT output and decide what to copy under the caps. */
    fun planImport(stdout: String): Result<Plan> {
        val lines = stdout.trimEnd().split('\n').filter { it.isNotBlank() }
        lines.firstOrNull { it.startsWith("rk_err=") }?.let {
            return Result.failure(IllegalStateException(it.removePrefix("rk_err=")))
        }
        val listed = lines.mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) return@mapNotNull null
            val size = line.substring(0, tab).toLongOrNull() ?: return@mapNotNull null
            Listed(line.substring(tab + 1), size)
        }.sortedWith(compareBy({ it.path != "SKILL.md" }, { it.path }))
        if (listed.none { it.path == "SKILL.md" }) return Result.failure(IllegalStateException("no_skill_md"))
        val files = mutableListOf<Listed>()
        val skipped = mutableListOf<String>()
        var total = 0L
        for (f in listed) {
            val tooBig = f.size > MAX_FILE_BYTES
            val overBudget = files.size >= MAX_FILES || total + f.size > MAX_TOTAL_BYTES
            // The seed sentinels mark a skill the app installed from its own assets; a copied
            // folder must never carry them in (it would pass as bundled, SkillManager).
            if (tooBig || overBudget || !isSafeRelativePath(f.path) || f.path in SEED_SENTINELS) {
                skipped += f.path
            } else {
                files += f
                total += f.size
            }
        }
        return Result.success(Plan(files, skipped))
    }

    fun isSafeRelativePath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith("/") && path.split('/').none { it == ".." || it.isEmpty() }

    /** A skill name usable as one folder name in Termux. */
    fun isSafeName(name: String): Boolean = name.matches(Regex("[A-Za-z0-9._-]{1,64}")) && name != "." && name != ".."

    /** Files to make executable: a shebang, or anything under scripts/. */
    fun isExecutable(relativePath: String, bytes: ByteArray): Boolean =
        relativePath.startsWith("scripts/") ||
            (bytes.size >= 2 && bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte())
}

private fun fail(code: String, detail: String? = null) = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("ok", false)
            put("error", code)
            detail?.let { put("detail", it) }
        }.toString()
    )
)

private fun termuxReady(context: Context): Boolean =
    TermuxIntegration.state(context) == TermuxIntegration.State.READY

private suspend fun script(context: Context, script: String, args: List<String>): CaptureResult =
    runCommandCapture(
        ctx = context,
        executable = "$TERMUX_BIN/bash",
        arguments = arrayOf("-c", script, "rikkahub", *args.toTypedArray()),
        workingDir = TERMUX_HOME,
    )


fun skillImportFromTermuxTool(
    context: Context,
    importer: SkillUrlImporter,
    settingsStore: SettingsStore,
    skillManager: SkillManager,
    callerAssistantId: String? = null,
): Tool = Tool(
    name = "skill_import_from_termux",
    description = "Install a skill from a folder in Termux - SKILL.md together with the reference " +
        "files and scripts beside it - so use_skill(name, path=...) can read them. For skills kept in " +
        "a Termux checkout (e.g. ~/project/skills/<name>). Skips .git and dependency folders; up to " +
        "${SkillTermuxBridge.MAX_FILES} files, ${SkillTermuxBridge.MAX_TOTAL_BYTES / 1_000_000} MB. " +
        "Re-importing updates the skill. Newly installed skills are auto-enabled for this assistant.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "Skill folder in Termux (contains SKILL.md)") })
                put("name", buildJsonObject { put("type", "string"); put("description", "Optional saved name override") })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val raw = input.jsonObject["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@Tool fail("missing_path")
        val override = input.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (!termuxReady(context)) return@Tool fail("termux_not_ready", "Set up Termux in Settings -> Termux first.")
        val folder = TermuxFiles.resolve(raw).trimEnd('/')
        val listing = script(context, SkillTermuxBridge.LIST_SCRIPT, listOf(folder)) as? CaptureResult.Success
            ?: return@Tool fail("termux_run_failed")
        val plan = SkillTermuxBridge.planImport(listing.stdout).getOrElse { return@Tool fail(it.message ?: "list_failed", folder) }

        val files = LinkedHashMap<String, ByteArray>()
        for (f in plan.files) {
            // Each file arrives in checked pieces: a single cut result used to decode into garbage
            // and be installed as if whole.
            val read = readTermuxBytes(scriptRunner(context), "$folder/${f.path}", SkillTermuxBridge.MAX_FILE_BYTES.toLong())
            if (read !is FileTransfer.Read) {
                return@Tool fail((read as FileTransfer.Failed).error, f.path)
            }
            files[f.path] = read.bytes
        }
        val skillMd = files["SKILL.md"]?.toString(Charsets.UTF_8) ?: return@Tool fail("no_skill_md")

        val namesBefore = existingSkillNames(skillManager)
        // The importer validates the frontmatter and name and records the source; then the whole
        // folder is written in one atomic swap with the SKILL.md it produced.
        val metadata = when (val r = importer.importFromText(skillMd, "termux:$folder", override)) {
            is SkillUrlImporter.Result.Err -> return@Tool fail(r.code, r.detail)
            is SkillUrlImporter.Result.Ok -> r.metadata
        }
        val savedSkillMd = skillManager.readSkillContent(metadata.name)?.toByteArray() ?: files.getValue("SKILL.md")
        val all = files.toMutableMap().apply { put("SKILL.md", savedSkillMd) }
        if (!skillManager.saveSkillFileBytesAtomically(metadata.name, all)) {
            return@Tool fail("save_failed", "SKILL.md was installed but its files could not be written.")
        }
        val outcome = applyAutoEnable(settingsStore, metadata.name, metadata.name in namesBefore, callerAssistantId)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("ok", true)
                    put("name", metadata.name)
                    put("source", "termux:$folder")
                    put("files", buildJsonArray { files.keys.forEach { add(JsonPrimitive(it)) } })
                    if (plan.skipped.isNotEmpty()) {
                        put("skipped", buildJsonArray { plan.skipped.forEach { add(JsonPrimitive(it)) } })
                    }
                    put("auto_enabled", outcome.autoEnabled)
                    put("hint", "Read a file with use_skill(name=\"${metadata.name}\", path=\"references/...\").")
                    // saveSkillFileBytesAtomically confirmed the in-app write; files are not re-read.
                }.withEffect(ToolEffect.VERIFIED).toString()
            )
        )
    },
)

fun skillExportToTermuxTool(
    context: Context,
    skillManager: SkillManager,
): Tool = Tool(
    name = "skill_export_to_termux",
    description = "Mirror an installed skill's folder into Termux at " +
        "~/.rikkahub/skills/<name>/ (replacing the previous mirror), so scripts the skill ships can run " +
        "there with termux_run_command. Shebang files and scripts/ become executable.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Installed skill name") })
            },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val name = input.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@Tool fail("missing_name")
        if (!SkillTermuxBridge.isSafeName(name)) return@Tool fail("invalid_name")
        val dir = skillManager.getSkillDir(name)?.takeIf { File(it, "SKILL.md").isFile }
            ?: return@Tool fail("unknown_skill", name)
        if (!termuxReady(context)) return@Tool fail("termux_not_ready", "Set up Termux in Settings -> Termux first.")

        val files = dir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".catalog-meta") }
            .map { it.relativeTo(dir).invariantSeparatorsPath to it }
            .filter { (rel, file) -> SkillTermuxBridge.isSafeRelativePath(rel) && file.length() <= SkillTermuxBridge.MAX_FILE_BYTES }
            .take(SkillTermuxBridge.MAX_FILES)
            .toList()
        val root = "${SkillTermuxBridge.MIRROR_ROOT}/$name"
        val reset = script(context, SkillTermuxBridge.RESET_SCRIPT, listOf(root)) as? CaptureResult.Success
        if (reset == null || reset.exitCode != 0) return@Tool fail("termux_write_failed", root)

        val executables = mutableListOf<String>()
        for ((rel, file) in files) {
            val bytes = file.readBytes()
            val target = "$root/$rel"
            val written = writeTermuxBytes(scriptRunner(context), target, bytes, append = false)
            if (written !is FileTransfer.Written) return@Tool fail("termux_write_failed", rel)
            if (SkillTermuxBridge.isExecutable(rel, bytes)) executables += target
        }
        if (executables.isNotEmpty()) script(context, SkillTermuxBridge.CHMOD_SCRIPT, executables)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("ok", true)
                    put("path", root)
                    put("files", files.size)
                    put("executable", buildJsonArray { executables.forEach { add(JsonPrimitive(it.removePrefix("$root/"))) } })
                    // Termux checked every file against its checksum before moving it into place.
                }.withEffect(ToolEffect.VERIFIED).toString()
            )
        )
    },
)
