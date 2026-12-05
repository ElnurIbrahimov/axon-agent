package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * True when this rootfs has both shells the runner and the terminal need. Checked without
 * following links: a guest's absolute link (bin/bash -> /usr/bin/bash) resolves only inside the guest.
 */
fun File.hasGuestShells(): Boolean = hasGuestFile("bin/sh") && hasGuestFile("bin/bash")

private fun File.hasGuestFile(relative: String): Boolean =
    java.nio.file.Files.exists(File(this, relative).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

class WorkspaceManager(
    private val baseDir: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
    private val shellRunner: WorkspaceShellRunner = HostShellRunner(),
    private val bindMounts: List<WorkspaceBindMount> = emptyList(),
    /** His Download folder, offered read-only at /download where he turns it on ([setDownloadMount]); null: not offered. */
    private val downloadFolder: WorkspaceDownloadFolder? = null,
    /** Wave 1, B6: the app's skill store, at /skills as a fresh read-only copy per command (writes discarded). */
    private val skillsFolder: WorkspaceDownloadFolder? = null,
    /** Wave 1, B6: the attachments, at /upload as a fresh copy of only the calling conversation's ones. */
    private val uploadFolder: WorkspaceDownloadFolder? = null,
    /** Wave 3: the app's spilled tool outputs, at /tool_outputs as a fresh read-only copy (the app writes them, not the workspace). */
    private val toolOutputsFolder: WorkspaceDownloadFolder? = null,
) {
    private val fileSystem = WorkspaceFileSystem(config)
    private val background = WorkspaceBackgroundProcesses()

    // 让 startBackground 的启动+注册 与 deleteWorkspace 的 killAll+删除 互斥:
    // 要么启动先完成(随后被 killAll 杀掉), 要么删除先完成(随后 shellRunner.start 因 rootfs
    // 缺失而失败并抛出), 不会出现"进程活着但 workspace 目录已删"的孤儿进程
    private val backgroundLifecycleLock = Any()

    // 按 target 长度降序, 保证 /a/b 优先于 /a 匹配
    private val sortedBindMounts = bindMounts.sortedByDescending { it.target.trimEnd('/').length }

    init {
        baseDir.mkdirs()
    }

    fun ensureWorkspace(root: String): File {
        val dir = workspaceDir(root)
        filesDir(root).mkdirs()
        linuxDir(root).mkdirs()
        tempDir(root).mkdirs()
        return dir
    }

    fun workspaceDir(root: String): File {
        requireValidRoot(root)
        return File(baseDir, root)
    }

    fun filesDir(root: String): File = File(workspaceDir(root), FILES_DIR)

    fun linuxDir(root: String): File = File(workspaceDir(root), LINUX_DIR)

    fun tempDir(root: String): File = File(workspaceDir(root), TEMP_DIR)

    /** A rootfs the runner can use: it execs /bin/bash, so sh alone (Alpine) is not enough. */
    fun hasRootfs(root: String): Boolean = linuxDir(root).hasGuestShells()

    fun deleteWorkspace(root: String): Boolean = synchronized(backgroundLifecycleLock) {
        // 先杀掉该 workspace 所有后台进程, 再删目录, 避免进程仍持有已删除目录下的 fd
        killAllBackground(root)
        downloadFolder?.drop(root)
        skillsFolder?.drop(root)
        uploadFolder?.drop(root)
        toolOutputsFolder?.drop(root)
        deleteTreeNoFollow(workspaceDir(root).toPath())
    }

    /**
     * Wave 1, B6: the AGENTS.md contents that may reach the system prompt: one Axon's file tools
     * wrote or he confirmed, by rootfs path and sha-256. Kept in the workspace folder, outside
     * anything a command sees, so a shell that rewrites an AGENTS.md can't vouch for it.
     */
    fun trustAgentsFile(root: String, path: String, sha256: String) = synchronized(agentsLock) {
        val file = File(workspaceDir(root), AGENTS_TRUST_FILE)
        val kept = (if (file.isFile) file.readLines() else emptyList())
            .filter { it.substringAfter('\t') != path }
            .takeLast(MAX_TRUSTED_AGENTS - 1)
        workspaceDir(root).mkdirs()
        file.writeText((kept + "$sha256\t$path").joinToString("\n", postfix = "\n"))
    }

    /** Whether [sha256] is the content of [path] that Axon wrote or he confirmed ([trustAgentsFile]). */
    fun agentsFileTrusted(root: String, path: String, sha256: String): Boolean = synchronized(agentsLock) {
        val file = File(workspaceDir(root), AGENTS_TRUST_FILE)
        file.isFile && file.readLines().any { it == "$sha256\t$path" }
    }

    private val agentsLock = Any()

    /**
     * Wave 3: every AGENTS.md a chat of [root] may load ([AGENTS_FILES] and any AGENTS.md in the
     * files area, the per-folder ones included, up to [MAX_AGENTS_WALK] entries deep and wide) whose
     * text Axon did not write and he did not confirm, with that text (up to [MAX_AGENTS_BYTES]).
     */
    fun untrustedAgentsFiles(root: String): List<Pair<String, String>> {
        val paths = LinkedHashSet(AGENTS_FILES)
        val files = filesDir(root)
        var seen = 0
        fun walk(dir: File, prefix: String, depth: Int) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (++seen > MAX_AGENTS_WALK) return
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                when {
                    child.isDirectory -> if (depth < 6) walk(child, relative, depth + 1)
                    child.name.equals("AGENTS.md", ignoreCase = true) -> paths += "$ROOTFS_WORKSPACE_DIR/$relative"
                }
            }
        }
        walk(files, "", 0)
        return paths.mapNotNull { path ->
            val text = agentsTextOf(root, path) ?: return@mapNotNull null
            if (text.isBlank() || agentsFileTrusted(root, path, sha256(text))) null else path to text
        }
    }

    private fun agentsTextOf(root: String, path: String): String? = try {
        val file = resolveRootfsFile(root, path)
        if (!file.isFile || file.length() > MAX_AGENTS_BYTES) null else String(file.readBytes(), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        System.err.println("WorkspaceManager: no AGENTS.md at $path: ${e.message}")
        null
    } catch (e: java.io.IOException) {
        System.err.println("WorkspaceManager: AGENTS.md at $path unreadable: ${e.message}")
        null
    }

    /** Whether [root]'s commands see his Download folder, read-only, at /download (off unless he turns it on). */
    fun downloadMountEnabled(root: String): Boolean =
        downloadFolder != null && File(workspaceDir(root), DOWNLOAD_MOUNT_MARKER).isFile

    /** Turns [root]'s read-only /download on or off; off deletes its copies. */
    fun setDownloadMount(root: String, enabled: Boolean) {
        val marker = File(workspaceDir(root), DOWNLOAD_MOUNT_MARKER)
        if (enabled) {
            checkNotNull(downloadFolder) { "No Download folder is offered here" }
            workspaceDir(root).mkdirs()
            marker.writeText("on\n")
        } else {
            marker.delete()
            downloadFolder?.drop(root)
        }
    }

    /** Whether any workspace has /download on: then a command in one may read his files. */
    fun anyDownloadMount(): Boolean =
        downloadFolder != null && baseDir.listFiles().orEmpty().any { File(it, DOWNLOAD_MOUNT_MARKER).isFile }

    /**
     * The mounts a command in [root] gets: the fixed ones; fresh read-only copies of the skill store
     * at /skills and of [uploads] (the calling conversation's attachments) at /upload (wave 1, B6:
     * the workspace never writes his app data); and a copy of his Download folder when on.
     */
    private fun mountsFor(root: String, uploads: List<File>): List<WorkspaceBindMount> = buildList {
        addAll(bindMounts)
        skillsFolder?.let { add(WorkspaceBindMount(it.refresh(root), SKILLS_DIR)) }
        toolOutputsFolder?.let { add(WorkspaceBindMount(it.refresh(root), TOOL_OUTPUTS_DIR)) }
        uploadFolder?.let { add(WorkspaceBindMount(it.refresh(root, uploads.map { f -> f.name to f }), UPLOAD_DIR)) }
        downloadFolder?.takeIf { downloadMountEnabled(root) }?.let { add(WorkspaceBindMount(it.refresh(root), DOWNLOAD_DIR)) }
    }

    /** Z1-C m8: deletes the read-only copies of every workspace that no longer exists (a restore removed it). */
    fun dropOrphanCopies() {
        val roots = baseDir.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.toSet()
        listOfNotNull(downloadFolder, skillsFolder, uploadFolder, toolOutputsFolder).forEach { it.dropAllExcept(roots) }
    }

    /**
     * Wave 3: the mounts his own terminal gets: the same fresh read-only copies a command gets
     * (/skills, /tool_outputs, /download when on), never the live folders, and no attachments
     * (no conversation is calling). Ruling: he edits skills in the app, not in the terminal.
     */
    fun terminalMounts(root: String): List<WorkspaceBindMount> = buildList {
        // Wave 5, M2: the terminal's own generations (forTerminal), never the agent commands'.
        skillsFolder?.let { add(WorkspaceBindMount(it.forTerminal(root), SKILLS_DIR)) }
        toolOutputsFolder?.let { add(WorkspaceBindMount(it.forTerminal(root), TOOL_OUTPUTS_DIR)) }
        downloadFolder?.takeIf { downloadMountEnabled(root) }?.let { add(WorkspaceBindMount(it.forTerminal(root), DOWNLOAD_DIR)) }
    }

    fun listFiles(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        limit: Int? = null,
    ): List<WorkspaceFileEntry> =
        if (limit == null) {
            fileSystem.list(areaDir(root, area), path)
        } else {
            fileSystem.list(areaDir(root, area), path, limit)
        }

    fun readText(
        root: String,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String = fileSystem.readText(filesDir(root), path, charset)

    fun writeText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.writeText(filesDir(root), path, text, overwrite, charset)

    fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val areaRoot = areaDir(root, area)
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        return fileSystem.importBytes(areaRoot, targetPath, inputStream)
    }

    fun fileSize(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Long {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file.length()
    }

    fun resolveFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): File {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file
    }

    fun exportFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ) {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 把 Rootfs 内的绝对路径映射到宿主机上的真实文件。
     *
     * bind mount 的 source 本身就是 Android 侧的普通目录, 因此 /skills 这类挂载路径
     * 可以直接用文件 IO 访问, 无需经过 PRoot; 只是 Rootfs 目录里对应位置是个空挂载点,
     * 按 [WorkspaceStorageArea.LINUX] 解析必然落空。
     */
    fun resolveRootfsPath(root: String, path: String, uploads: List<File> = emptyList()): RootfsLocation {
        val trimmed = path.trim().trimEnd('/').ifBlank { "/" }
        require(trimmed.startsWith("/")) { "Rootfs path must be absolute: $path" }
        fun under(dir: String) = trimmed == dir || trimmed.startsWith("$dir/")

        // His Download folder, the skill store and the attachments, read through the same kind of
        // copy a command sees; a lookup's own copy never prunes a running command's (m7).
        val download = downloadFolder?.takeIf { downloadMountEnabled(root) }
        if (download != null && under(DOWNLOAD_DIR)) {
            return RootfsLocation(download.lookup(root), trimmed.removePrefix(DOWNLOAD_DIR).trimStart('/'))
        }
        if (skillsFolder != null && under(SKILLS_DIR)) {
            return RootfsLocation(skillsFolder.lookup(root), trimmed.removePrefix(SKILLS_DIR).trimStart('/'))
        }
        if (toolOutputsFolder != null && under(TOOL_OUTPUTS_DIR)) {
            return RootfsLocation(toolOutputsFolder.lookup(root), trimmed.removePrefix(TOOL_OUTPUTS_DIR).trimStart('/'))
        }
        if (uploadFolder != null && under(UPLOAD_DIR)) {
            return RootfsLocation(uploadFolder.lookup(root, uploads.map { it.name to it }), trimmed.removePrefix(UPLOAD_DIR).trimStart('/'))
        }

        sortedBindMounts.forEach { mount ->
            val target = mount.target.trimEnd('/')
            if (trimmed == target) return RootfsLocation(mount.source, "")
            if (trimmed.startsWith("$target/")) {
                return RootfsLocation(mount.source, trimmed.removePrefix("$target/"))
            }
        }

        if (trimmed == ROOTFS_WORKSPACE_DIR || trimmed.startsWith("$ROOTFS_WORKSPACE_DIR/")) {
            return RootfsLocation(
                rootDir = filesDir(root),
                relativePath = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/'),
            )
        }

        // 内核伪文件系统: 显式拒绝, 而不是回落到一个必然读不到的物理路径
        KERNEL_FS_MOUNTS.firstOrNull { trimmed == it || trimmed.startsWith("$it/") }?.let {
            error("$it is a kernel filesystem and cannot be read as a file, use workspace_shell instead")
        }

        return RootfsLocation(linuxDir(root), trimmed.trimStart('/'))
    }

    /**
     * True when [path] (absolute, inside the rootfs) runs through a symlink that exists on disk.
     * Writes go through PRoot, which follows guest symlinks, so `/workspace/s/x` lands wherever
     * `s` points; an approval check that reads only the literal path must treat that as outside.
     * Fails closed: a path that cannot be resolved counts as crossing.
     */
    fun rootfsPathCrossesSymlink(
        root: String,
        path: String,
        isLink: (File) -> Boolean = { java.nio.file.Files.isSymbolicLink(it.toPath()) },
    ): Boolean {
        // The read-only copies are never written through (the tools refuse them); no copy is made to check.
        if (READ_ONLY_COPIES.any { path.trim() == it || path.trim().startsWith("$it/") }) return false
        val location = runCatching { resolveRootfsPath(root, path) }.getOrElse { return true }
        var current = location.rootDir
        for (segment in location.relativePath.split('/').filter { it.isNotEmpty() }) {
            current = File(current, segment)
            if (isLink(current)) return true
            // Nothing further exists, so the write creates plain files from here on.
            if (!current.exists()) return false
        }
        return false
    }

    fun rootfsFileSize(root: String, path: String, uploads: List<File> = emptyList()): Long =
        resolveRootfsFile(root, path, uploads).also { it.requireReadableFile(path) }.length()

    fun exportRootfsFile(root: String, path: String, outputStream: OutputStream, uploads: List<File> = emptyList()) {
        val file = resolveRootfsFile(root, path, uploads)
        file.requireReadableFile(path)
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /** 按 Rootfs 内绝对路径递归列出目录树, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    fun rootfsTree(root: String, path: String, maxDepth: Int = 10, uploads: List<File> = emptyList()): WorkspaceTreeResult {
        val location = resolveRootfsPath(root, path, uploads)
        return fileSystem.tree(location.rootDir, location.relativePath, maxDepth)
    }

    private fun resolveRootfsFile(root: String, path: String, uploads: List<File> = emptyList()): File {
        val location = resolveRootfsPath(root, path, uploads)
        return fileSystem.resolve(location.rootDir, location.relativePath)
    }

    private fun File.requireReadableFile(path: String) {
        require(exists()) { "File does not exist: $path" }
        require(isFile) { "Path is not a file: $path" }
    }

    fun deleteFile(
        root: String,
        path: String,
        recursive: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Boolean =
        fileSystem.delete(areaDir(root, area), path, recursive)

    fun moveFile(root: String, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry =
        fileSystem.move(filesDir(root), source, target, overwrite)

    fun glob(root: String, pattern: String, path: String = ""): List<WorkspaceFileEntry> =
        fileSystem.glob(filesDir(root), pattern, path)

    fun grep(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> =
        fileSystem.grep(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        shellCompatibilityMode: Boolean = false,
        /** The calling conversation's attachments, the only files /upload shows (wave 1, B6). */
        uploads: List<File> = emptyList(),
    ): WorkspaceCommandResult {
        require(command.isNotBlank()) { "Command is required" }
        val workingDir = resolveCommandWorkingDir(root, cwd)

        return shellRunner.execute(
            WorkspaceShellContext(
                root = root,
                command = command,
                cwd = cwd,
                filesDir = filesDir(root),
                linuxDir = linuxDir(root),
                tempDir = tempDir(root),
                workingDir = workingDir,
                timeoutMillis = timeoutMillis,
                stdin = stdin,
                bindMounts = mountsFor(root, uploads),
                shellCompatibilityMode = shellCompatibilityMode,
            )
        )
    }

    /**
     * Starts [command] as a long-lived background process for [root]. The process runs
     * in the foreground of its own proot invocation; the caller polls/kills it via
     * [backgroundStatus]/[killBackground]. Throws IllegalStateException if [root] is
     * already at the running-process cap.
     */
    fun startBackground(
        root: String,
        command: String,
        cwd: String = "",
        shellCompatibilityMode: Boolean = false,
        uploads: List<File> = emptyList(),
    ): BackgroundStatus =
        synchronized(backgroundLifecycleLock) {
            require(command.isNotBlank()) { "Command is required" }
            val workingDir = resolveCommandWorkingDir(root, cwd)

            val process = shellRunner.start(
                WorkspaceShellContext(
                    root = root,
                    command = command,
                    cwd = cwd,
                    filesDir = filesDir(root),
                    linuxDir = linuxDir(root),
                    tempDir = tempDir(root),
                    workingDir = workingDir,
                    timeoutMillis = 0L,
                    bindMounts = mountsFor(root, uploads),
                    shellCompatibilityMode = shellCompatibilityMode,
                )
            )
            background.start(root, process, command, cwd)
        }

    fun backgroundStatus(root: String, id: String): BackgroundStatus? = background.status(root, id)

    fun listBackground(root: String): List<BackgroundStatus> = background.list(root)

    fun killBackground(root: String, id: String): Boolean = background.kill(root, id)

    fun killAllBackground(root: String) = background.killAll(root)

    private fun resolveCommandWorkingDir(root: String, cwd: String): File {
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.exists()) { "Working directory does not exist: $cwd" }
        require(workingDir.isDirectory) { "Working path is not a directory: $cwd" }
        return workingDir
    }

    private fun requireValidRoot(root: String) {
        require(root.matches(ROOT_NAME_REGEX)) {
            "Invalid workspace root name: $root"
        }
    }

    private fun areaDir(root: String, area: WorkspaceStorageArea): File = when (area) {
        WorkspaceStorageArea.FILES -> filesDir(root)
        WorkspaceStorageArea.LINUX -> linuxDir(root)
    }

    fun cleanupAllTempDirs() {
        dropOrphanCopies()
        val roots = baseDir.listFiles()?.filter { it.isDirectory } ?: return
        for (dir in roots) {
            val root = dir.name
            if (!root.matches(ROOT_NAME_REGEX)) continue
            // PRoot temp files
            deleteTreeNoFollow(tempDir(root).toPath())
            // Rootfs /tmp and /var/tmp; a guest's link in there is removed, never followed
            deleteTreeNoFollow(File(linuxDir(root), "tmp").toPath())
            deleteTreeNoFollow(File(linuxDir(root), "var/tmp").toPath())
        }
    }

    companion object {
        private const val FILES_DIR = "files"
        private const val LINUX_DIR = "linux"
        private const val TEMP_DIR = "tmp"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L

        /** Rootfs 内工作区文件区的挂载点 */
        const val ROOTFS_WORKSPACE_DIR = "/workspace"

        /** Where his Download folder appears, read-only, when he turns it on. */
        const val DOWNLOAD_DIR = "/download"

        /** The skill store, a read-only copy (wave 1, B6). */
        const val SKILLS_DIR = "/skills"

        /** The calling conversation's attachments, a read-only copy (wave 1, B6). */
        const val UPLOAD_DIR = "/upload"

        /** The app's spilled tool outputs, a read-only copy (wave 3). */
        const val TOOL_OUTPUTS_DIR = "/tool_outputs"

        /** The mounts that are fresh copies per command: a write there is discarded. */
        val READ_ONLY_COPIES = listOf(DOWNLOAD_DIR, SKILLS_DIR, UPLOAD_DIR, TOOL_OUTPUTS_DIR)

        /** The marker file in a workspace folder that turns /download on. */
        private const val DOWNLOAD_MOUNT_MARKER = "download.mount"

        /** The AGENTS.md contents that may reach the prompt ([trustAgentsFile]). */
        private const val AGENTS_TRUST_FILE = "agents.trusted"
        private const val MAX_TRUSTED_AGENTS = 64

        /** The AGENTS.md files every chat of a workspace reads (its cwd's own is read too, per chat). */
        val AGENTS_FILES = listOf("/root/.agents/AGENTS.md", "/workspace/AGENTS.md")

        /** How many entries the AGENTS.md walk reads at most, and the largest AGENTS.md the prompt takes. */
        private const val MAX_AGENTS_WALK = 4_000
        private const val MAX_AGENTS_BYTES = 64L * 1024

        /** Hex sha-256 of [text] as UTF-8: the hash an AGENTS.md is trusted by. */
        fun sha256(text: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** 由宿主机透传的内核伪文件系统, 只能通过 shell 访问 */
        val KERNEL_FS_MOUNTS = listOf("/dev", "/proc", "/sys")

        private val ROOT_NAME_REGEX = Regex("[A-Za-z0-9._-]+")
    }
}

/** Rootfs 内绝对路径在宿主机上的落点 */
data class RootfsLocation(
    val rootDir: File,
    val relativePath: String,
)
