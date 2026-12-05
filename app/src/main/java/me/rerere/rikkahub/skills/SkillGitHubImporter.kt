package me.rerere.rikkahub.skills

import android.util.Log
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL

/** A skill folder on GitHub: the repository, the branch and the folder's path in it. */
internal data class GitHubSkillFolder(
    val owner: String,
    val repo: String,
    val branch: String,
    val path: String,
)

private val GITHUB_TREE = Regex("""https://github\.com/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)(?:/tree/([^/?#]+)(/[^?#]*)?)?""")
private val GITHUB_BLOB = Regex("""https://github\.com/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/blob/([^/?#]+)/((?:[^?#]*/)?)SKILL\.md""")
private val GITHUB_RAW = Regex("""https://raw\.githubusercontent\.com/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)/([^/?#]+)/((?:[^?#]*/)?)SKILL\.md""")

/**
 * The GitHub skill folder [url] points at, or null when it points at none: a repository or
 * `tree/` folder URL, or a `blob/` or raw.githubusercontent.com link to a SKILL.md (the folder
 * around it is the skill). A skill is a folder (SKILL.md plus scripts/, references/, assets/),
 * so all three install the whole folder.
 */
internal fun githubSkillFolder(url: String): GitHubSkillFolder? {
    val trimmed = url.trim().trimEnd('/')
    GITHUB_TREE.matchEntire(trimmed)?.let { m ->
        return GitHubSkillFolder(
            owner = m.groupValues[1],
            repo = m.groupValues[2],
            branch = m.groupValues[3].ifBlank { "HEAD" },
            path = m.groupValues[4].trim('/'),
        )
    }
    (GITHUB_BLOB.matchEntire(trimmed) ?: GITHUB_RAW.matchEntire(trimmed))?.let { m ->
        return GitHubSkillFolder(
            owner = m.groupValues[1],
            repo = m.groupValues[2],
            branch = m.groupValues[3],
            path = m.groupValues[4].trim('/'),
        )
    }
    return null
}

/**
 * Why a skill folder's SKILL.md cannot be installed, or null when it can. Checked before any
 * file is downloaded or the installed folder is swapped.
 */
internal fun skillFolderRefusal(skillMd: String): String? {
    val frontmatter = SkillFrontmatterParser.parse(skillMd)
    val name = frontmatter["name"]
    if (name.isNullOrBlank()) return "SKILL.md is missing the required 'name' field"
    // The GitHub path must run the same name gate every other
    // install path enforces; odd directory names used to enter the skills root.
    if (!isValidSkillName(name)) {
        return "Invalid skill name '$name' - must be 1..$MAX_SKILL_NAME_CHARS chars of [a-z0-9-_]"
    }
    if (frontmatter["description"].isNullOrBlank()) return SKILL_MISSING_DESCRIPTION
    return null
}

/**
 * Installs a whole skill folder from GitHub through the contents API: SKILL.md and every file
 * beside it, as bytes, saved atomically. Shared by the Skills page and the agent's
 * `skill_install_from_url`, which used to fetch SKILL.md alone and left scripts/ and
 * references/ behind. Blocking: call it off the main thread.
 */
class SkillGitHubImporter(private val skillManager: SkillManager) {

    sealed class Result {
        data class Ok(val name: String, val files: Int) : Result()
        data class Err(val message: String) : Result()
    }

    fun install(repoUrl: String): Result = try {
        importFolder(repoUrl)
    } catch (e: Exception) {
        Log.w(TAG, "GitHub skill import failed for $repoUrl", e)
        Result.Err(e.message ?: "Unknown error")
    }

    private fun importFolder(repoUrl: String): Result {
        val info = githubSkillFolder(repoUrl) ?: return Result.Err("Invalid GitHub repository URL")

        // Collect all files recursively via GitHub Contents API
        val files = mutableListOf<Pair<String, String>>() // relativePath -> downloadUrl
        val listed = listFilesRecursively(info.owner, info.repo, info.branch, info.path, info.path, files)
        if (!listed) return Result.Err("Failed to list GitHub directory contents")

        val skillMdEntry = files.find { it.first == "SKILL.md" }
            ?: return Result.Err("No SKILL.md found in the directory")

        val skillMdContent = downloadText(skillMdEntry.second, SKILL_IMPORT_MAX_FILE_BYTES)
            ?: return Result.Err("Failed to download SKILL.md — check the URL and your network")

        skillFolderRefusal(skillMdContent)?.let { return Result.Err(it) }
        val name = SkillFrontmatterParser.parse(skillMdContent)["name"]
            ?: return Result.Err("SKILL.md is missing the required 'name' field")

        // Bytes, not text: binary assets (PNG etc.) were silently
        // corrupted by the readText()/toByteArray() round-trip.
        val fileContents = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        for ((relativePath, downloadUrl) in files) {
            val bytes = downloadBytes(downloadUrl, SKILL_IMPORT_MAX_FILE_BYTES)
                ?: return Result.Err("Failed to download file: $relativePath")
            totalBytes += bytes.size
            if (totalBytes > SKILL_IMPORT_MAX_TOTAL_BYTES) {
                return Result.Err("Skill import exceeds the ${SKILL_IMPORT_MAX_TOTAL_BYTES / (1024 * 1024)}MB total size cap")
            }
            fileContents[relativePath] = bytes
        }

        val saved = skillManager.saveSkillFileBytesAtomically(name, fileContents)
        if (!saved) return Result.Err("Failed to save skill files")
        return Result.Ok(name, fileContents.size)
    }

    private fun listFilesRecursively(
        owner: String,
        repo: String,
        branch: String,
        dirPath: String,
        basePath: String,
        result: MutableList<Pair<String, String>>,
        depth: Int = 0,
    ): Boolean {
        // Bound the walk: depth, file count, and the listing response size
        // (a hostile repo could otherwise stream an unbounded tree through memory + disk).
        if (depth > SKILL_IMPORT_MAX_DEPTH) {
            Log.w(TAG, "GitHub skill import aborted: directory depth exceeds $SKILL_IMPORT_MAX_DEPTH")
            return false
        }
        val apiUrl = "https://api.github.com/repos/$owner/$repo/contents/$dirPath?ref=$branch"
        val json = downloadText(apiUrl, SKILL_IMPORT_MAX_LISTING_BYTES) ?: return false
        val array = JSONArray(json)
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val type = item.getString("type")
            val itemPath = item.getString("path")
            val relativePath = itemPath.removePrefix("$basePath/").removePrefix(basePath)
            when (type) {
                "file" -> {
                    val downloadUrl = item.optString("download_url").takeIf { it.isNotBlank() }
                        ?: return false
                    result.add(relativePath to downloadUrl)
                    if (result.size > SKILL_IMPORT_MAX_FILES) {
                        Log.w(TAG, "GitHub skill import aborted: more than $SKILL_IMPORT_MAX_FILES files")
                        return false
                    }
                }

                "dir" -> {
                    val ok = listFilesRecursively(owner, repo, branch, itemPath, basePath, result, depth + 1)
                    if (!ok) return false
                }
            }
        }
        return true
    }

    /** Https-only, capped, byte-oriented download for skill imports. */
    private fun downloadBytes(url: String, maxBytes: Long): ByteArray? {
        val parsed = try {
            URL(url)
        } catch (e: MalformedURLException) {
            Log.w(TAG, "GitHub skill import: bad download address", e)
            return null
        }
        if (!parsed.protocol.equals("https", ignoreCase = true)) return null
        val connection = parsed.openConnection() as? HttpURLConnection ?: return null
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        return try {
            if (connection.responseCode != 200) return null
            connection.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadText(url: String, maxBytes: Long): String? =
        downloadBytes(url, maxBytes)?.toString(Charsets.UTF_8)

    companion object {
        private const val TAG = "SkillGitHubImporter"

        // GitHub import caps mirror SkillZipImporter's (200 entries / 20MB)
        // so no install path is unbounded; the per-file cap keeps one giant asset from
        // stuffing memory, and the depth cap bounds the recursive listing walk.
        private const val SKILL_IMPORT_MAX_FILES = 200
        private const val SKILL_IMPORT_MAX_FILE_BYTES = 2L * 1024 * 1024
        private const val SKILL_IMPORT_MAX_TOTAL_BYTES = 20L * 1024 * 1024
        private const val SKILL_IMPORT_MAX_DEPTH = 6
        private const val SKILL_IMPORT_MAX_LISTING_BYTES = 2L * 1024 * 1024
    }
}
