package me.rerere.rikkahub.data.files

import android.content.Context
import java.io.File
import me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace
import me.rerere.rikkahub.data.ai.tools.local.globToRegex

/** One file/dir hit from [FileSearchService.search]. */
data class FileHit(
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
    val isDir: Boolean,
)

/**
 * Brief round - bounded on-device file search over the app's own sandbox areas
 * (agent workspace + upload/images/videos folders). Substring match by default; a
 * query containing `*` or `?` is treated as a glob over the file NAME (reusing the
 * FileManagerTool glob semantics). Hidden entries are skipped, traversal is capped,
 * and the caller supplies the roots so JVM tests can point it at a temp dir.
 */
object FileSearchService {

    const val DEFAULT_LIMIT = 50
    const val DEFAULT_VISIT_CAP = 5_000

    fun defaultRoots(context: Context): List<File> = buildList {
        add(File(context.filesDir, FileFolders.UPLOAD))
        add(File(context.filesDir, FileFolders.IMAGES))
        add(File(context.filesDir, FileFolders.VIDEOS))
        runCatching { add(File(AgentWorkspace.rootPath())) }
    }

    fun search(
        query: String,
        roots: List<File>,
        limit: Int = DEFAULT_LIMIT,
        visitCap: Int = DEFAULT_VISIT_CAP,
    ): List<FileHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val glob = trimmed.contains('*') || trimmed.contains('?')
        val regex = if (glob) globToRegex(trimmed) else null
        val needle = trimmed.lowercase()

        val prefixHits = mutableListOf<FileHit>()
        val containsHits = mutableListOf<FileHit>()
        var visited = 0

        fun visit(dir: File) {
            if (visited >= visitCap) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (visited >= visitCap) return
                visited++
                val name = child.name
                if (name.startsWith('.')) continue
                val isMatch = if (regex != null) {
                    regex.matches(name)
                } else {
                    name.lowercase().contains(needle)
                }
                if (isMatch) {
                    val hit = FileHit(
                        path = child.absolutePath,
                        name = name,
                        sizeBytes = if (child.isDirectory) 0L else child.length(),
                        modifiedAtMs = child.lastModified(),
                        isDir = child.isDirectory,
                    )
                    if (!glob && name.lowercase().startsWith(needle)) {
                        prefixHits.add(hit)
                    } else {
                        containsHits.add(hit)
                    }
                }
                if (child.isDirectory) visit(child)
            }
        }

        roots.forEach { root -> if (root.isDirectory) visit(root) }
        return (prefixHits.sortedByDescending { it.modifiedAtMs } +
            containsHits.sortedByDescending { it.modifiedAtMs })
            .take(limit)
    }
}
