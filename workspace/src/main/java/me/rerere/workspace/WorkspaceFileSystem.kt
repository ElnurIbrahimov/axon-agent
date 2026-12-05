package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.name

class WorkspaceFileSystem(
    private val config: WorkspaceConfig = WorkspaceConfig(),
) {
    fun list(root: File, path: String = "", limit: Int = config.maxListEntries): List<WorkspaceFileEntry> {
        val dir = resolvePath(root, path)
        require(dir.exists()) { "Path does not exist: $path" }
        require(dir.isDirectory) { "Path is not a directory: $path" }
        return dir.listFiles()
            .orEmpty()
            .filter { !it.name.startsWith(".l2s.") }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .take(limit)
            .map { it.toEntry(root) }
    }

    fun readText(root: File, path: String, charset: Charset = StandardCharsets.UTF_8): String {
        val file = resolvePath(root, path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        require(file.length() <= config.maxReadBytes) {
            "File is too large to read: ${file.length()} bytes"
        }
        return file.readText(charset)
    }

    fun writeText(
        root: File,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry {
        val bytes = text.toByteArray(charset)
        require(bytes.size <= config.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes"
        }
        val file = resolvePath(root, path)
        require(!file.exists() || overwrite) { "File already exists: $path" }
        require(!file.exists() || file.isFile) { "Path is not a file: $path" }
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file.toEntry(root)
    }

    fun importBytes(root: File, path: String, inputStream: InputStream): WorkspaceFileEntry {
        val file = resolvePath(root, path)
        file.parentFile?.mkdirs()
        val target = if (!file.exists()) file else resolveConflict(file)
        try {
            inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= config.maxImportBytes) { "File is too large to import: more than ${config.maxImportBytes} bytes" }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: IllegalArgumentException) {
            target.delete()
            throw e
        }
        return target.toEntry(root)
    }

    private fun resolveConflict(file: File): File {
        val stem = file.nameWithoutExtension
        val ext = file.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        var n = 1
        var candidate: File
        do { candidate = File(file.parentFile, "$stem ($n)$ext"); n++ } while (candidate.exists())
        return candidate
    }

    /**
     * Deletes [path]. A symlink is deleted as a link, never its target, and a folder's tree is
     * deleted without following the links inside it out of the tree.
     */
    fun delete(root: File, path: String, recursive: Boolean = false): Boolean {
        require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
        val link = lexicalPath(root, path).toPath()
        if (Files.isSymbolicLink(link)) return Files.deleteIfExists(link)
        val file = resolvePath(root, path)
        require(file.path != root.canonicalFile.path) { "Refusing to delete workspace root" }
        if (!file.exists()) return false
        return if (file.isDirectory) {
            require(recursive) { "Directory delete requires recursive = true" }
            deleteTreeNoFollow(file.toPath())
        } else {
            file.delete()
        }
    }

    /** [path] under [root] with its parent resolved but its last part kept as named, so a link stays a link. */
    private fun lexicalPath(root: File, path: String): File {
        root.mkdirs()
        val normalized = path.replace('\\', '/').trim().trim('/')
        require(!normalized.contains('\u0000')) { "Path contains invalid character" }
        val rootFile = root.canonicalFile
        val candidate = File(rootFile, normalized)
        val parent = candidate.parentFile?.canonicalFile ?: rootFile
        require(parent.path == rootFile.path || parent.path.startsWith(rootFile.path + File.separator)) {
            "Path escapes workspace root: $path"
        }
        return File(parent, candidate.name)
    }

    fun move(root: File, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry {
        require(source.isNotBlank() && source != ".") { "Refusing to move workspace root" }
        require(target.isNotBlank() && target != ".") { "Refusing to replace workspace root" }
        val sourceFile = resolvePath(root, source)
        val targetLink = lexicalPath(root, target)
        val targetFile = if (Files.isSymbolicLink(targetLink.toPath())) targetLink else resolvePath(root, target)
        require(targetFile.path != root.canonicalFile.path) { "Refusing to replace workspace root" }
        // Replacing the source itself or a folder holding it deleted the source before the rename.
        require(!sourceFile.toPath().startsWith(targetFile.toPath())) {
            "Refusing to move $source onto itself or a folder that holds it"
        }
        require(sourceFile.exists()) { "Source does not exist: $source" }
        if (Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            require(overwrite) { "Target already exists: $target" }
            deleteTreeNoFollow(targetFile.toPath())
        }
        targetFile.parentFile?.mkdirs()
        require(sourceFile.renameTo(targetFile)) {
            "Failed to move $source to $target"
        }
        return targetFile.toEntry(root)
    }

    /**
     * 递归列出目录内容为一棵树 (目录优先, 同级按名称排序, 与 [list] 一致)。
     * 条目数达到 [WorkspaceConfig.maxListEntries] 或深度超过 [maxDepth] 时截断,
     * 通过 [WorkspaceTreeResult.truncated] 显式告知调用方。
     */
    fun tree(root: File, path: String = "", maxDepth: Int = 10): WorkspaceTreeResult {
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        require(start.isDirectory) { "Path is not a directory: $path" }

        val entries = mutableListOf<WorkspaceTreeEntry>()
        var truncated = false

        fun walkDir(dir: File, depth: Int) {
            if (depth > maxDepth) {
                truncated = true
                return
            }
            val children = dir.listFiles()
                .orEmpty()
                .filter { !it.name.startsWith(".l2s.") }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            for (child in children) {
                if (entries.size >= config.maxListEntries) {
                    truncated = true
                    return
                }
                entries += WorkspaceTreeEntry(
                    path = child.relativePath(start),
                    name = child.name,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isFile) child.length() else 0L,
                    depth = depth,
                )
                if (child.isDirectory) walkDir(child, depth + 1)
                if (truncated) return
            }
        }
        walkDir(start, 1)

        return WorkspaceTreeResult(entries = entries, truncated = truncated)
    }

    fun glob(root: File, pattern: String, path: String = ""): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        return walk(start) { paths ->
            paths
                .filter { Files.isRegularFile(it) || Files.isDirectory(it) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .filter { matcher.matches(root.toPath().relativize(it).normalizeForMatch()) }
                .take(config.maxListEntries)
                .map { it.toFile().toEntry(root) }
                .toList()
        }
    }

    fun grep(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> {
        require(query.isNotBlank()) { "Search query is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob
            ?.takeIf { it.isNotBlank() }
            ?.let { FileSystems.getDefault().getPathMatcher("glob:$it") }

        val results = mutableListOf<WorkspaceSearchMatch>()
        walk(start) { paths ->
            paths
                .filter { Files.isRegularFile(it) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .forEach { path ->
                    if (results.size >= config.maxSearchResults) return@forEach
                    if (includeMatcher != null &&
                        !includeMatcher.matches(root.toPath().relativize(path).normalizeForMatch())
                    ) {
                        return@forEach
                    }
                    val file = path.toFile()
                    if (file.length() > config.maxReadBytes) return@forEach
                    file.useLines(StandardCharsets.UTF_8) { lines ->
                        lines.forEachIndexed { index, line ->
                            if (results.size >= config.maxSearchResults) return@useLines
                            if (matcher.containsMatchIn(line)) {
                                results += WorkspaceSearchMatch(
                                    path = file.relativePath(root),
                                    line = index + 1,
                                    text = line,
                                )
                            }
                        }
                    }
                }
        }
        return results
    }

    private fun <T> walk(start: File, block: (Sequence<Path>) -> T): T =
        Files.walk(start.toPath()).use { stream ->
            block(stream.iterator().asSequence())
        }

    private fun resolvePath(root: File, path: String): File {
        root.mkdirs()
        val normalized = path
            .replace('\\', '/')
            .trim()
            .trimStart('/')
            .ifBlank { "." }
        require(!normalized.contains('\u0000')) { "Path contains invalid character" }

        val rootFile = root.canonicalFile
        val target = if (normalized == ".") rootFile else File(rootFile, normalized).canonicalFile
        val rootPath = rootFile.path
        val targetPath = target.path
        require(targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            "Path escapes workspace root: $path"
        }
        return target
    }

    fun resolve(root: File, path: String): File = resolvePath(root, path)

    private fun File.toEntry(root: File): WorkspaceFileEntry = WorkspaceFileEntry(
        path = relativePath(root),
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isFile) length() else 0L,
        updatedAt = lastModified(),
    )

    private fun File.relativePath(root: File): String {
        val rootCanonical = root.canonicalFile
        val parentCanonical = (parentFile ?: rootCanonical).canonicalFile
        return File(parentCanonical, name).relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
    }

    private fun Path.normalizeForMatch(): Path =
        FileSystems.getDefault().getPath(relativeToString())

    private fun Path.relativeToString(): String =
        joinToString("/") { it.name }
}

/**
 * Deletes [start] without following links: a link is removed as a link, and a folder's tree is
 * walked without leaving it through a link. Like [File.deleteRecursively] it keeps going past a
 * part it cannot delete and returns false only when something is left.
 */
internal fun deleteTreeNoFollow(start: Path): Boolean {
    if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) return true
    var clean = true
    fun remove(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: java.io.IOException) {
            clean = false
        }
    }
    Files.walkFileTree(start, object : java.nio.file.SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
            java.nio.file.FileVisitResult.CONTINUE.also { remove(file) }

        override fun visitFileFailed(file: Path, exc: java.io.IOException) =
            java.nio.file.FileVisitResult.CONTINUE.also { remove(file) }

        override fun postVisitDirectory(dir: Path, exc: java.io.IOException?) =
            java.nio.file.FileVisitResult.CONTINUE.also { remove(dir) }
    })
    return clean
}
