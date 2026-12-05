package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * His Download folder ([source]) as a workspace sees it at /download (C3), read-only.
 *
 * PRoot binds only `host:guest` (`-b`, no read-only form), and the app holds All files access, so
 * binding [source] itself would let any workspace command write and delete there. Instead each
 * command gets a fresh copy ([refresh]): a new folder under [copies] that no command has seen,
 * its files made read-only. Unchanged files are hard links to the last copy (checked without
 * following any link a command planted there); changed ones are copied from [source], which is
 * only ever read. What a command writes inside /download stays in that copy and is gone from the
 * next one. The last two copies are kept, so a background command keeps its own.
 *
 * Files over [maxFileBytes], past [maxTotalBytes] or [maxFiles] in all, deeper than [maxDepth]
 * and links in [source] are left out.
 */
class WorkspaceDownloadFolder(
    private val source: File,
    private val copies: File,
    private val maxFileBytes: Long = 64L * 1024 * 1024,
    private val maxTotalBytes: Long = 512L * 1024 * 1024,
    private val maxFiles: Int = 4_000,
    private val maxDepth: Int = 8,
    /** A file's ctime in ms, or null where it can't be read (a test's stand-in where the host has no unix:ctime). */
    private val ctimeOf: ((Path) -> Long?)? = null,
    /** Makes the hard link [target] to [existing] (a test watches it). */
    private val linker: (target: Path, existing: Path) -> Unit = { target, existing -> Files.createLink(target, existing) },
) {
    private val lock = Any()

    /**
     * A fresh read-only copy of [source] for [root]: the folder to bind at /download (or /skills).
     * Wave 1, B6: with [entries], only those files of [source] (by name in the copy, each a plain
     * file inside [source]): /upload gets this conversation's attachments and nothing else.
     */
    fun refresh(root: String, entries: List<Pair<String, File>>? = null): File = synchronized(lock) {
        val dir = File(copies, root).apply { mkdirs() }
        val previous = generations(dir).lastOrNull()
        val next = newGeneration(dir)
        var made = 0
        var total = 0L
        for ((relative, file) in entries?.let(::inSource) ?: wanted()) {
            val size = file.length()
            if (made >= maxFiles || total + size > maxTotalBytes) break
            val target = File(next, relative)
            target.parentFile?.mkdirs()
            try {
                if (!linkUnchanged(previous, relative, file, target)) {
                    Files.copy(file.toPath(), target.toPath())
                    target.setLastModified(file.lastModified())
                }
                target.setWritable(false, false)
                made++
                total += size
            } catch (e: IOException) {
                // An unreadable file is left out of the copy; the rest still arrive.
                System.err.println("WorkspaceDownloadFolder: left out $relative: ${e.message}")
            }
        }
        generations(dir).dropLast(2).forEach {
            deleteCopy(it.toPath())
            File(dir, it.name + DONE).delete()
        }
        // When this copy was finished (after the old ones went: an unlink moves a shared file's
        // ctime), kept beside it where no command sees it (m4). The stamp is the copy's own newest
        // ctime, read from the clock [tampered] reads, not the wall clock: the kernel stamps files
        // from a coarse tick, so a rewrite a moment after the copy used to carry a ctime at or
        // before a currentTimeMillis() taken later, and the tampered copy was linked into the next
        // one (nine runs in ten on Linux). The copy is handed out only once that file clock has
        // moved past the stamp, so whatever a command changes is strictly newer.
        val stamp = File(dir, next.name + DONE)
        val newest = newestCtime(next)
        stamp.writeText((newest ?: System.currentTimeMillis()).toString())
        if (newest != null && ctimeOf == null) awaitFileClockPast(stamp.toPath(), newest)
        next
    }

    /**
     * A copy for a file tool's lookup (C review m7): its own generations, so a lookup never prunes
     * the copy a running background command still uses.
     */
    fun lookup(root: String, entries: List<Pair<String, File>>? = null): File = refresh(root + LOOKUP, entries)

    /**
     * A copy for his workspace terminal (wave 5, M2): its own generations, so agent commands never
     * delete a tab's copy and opening a tab never prunes a running command's.
     */
    fun forTerminal(root: String): File = refresh(root + TERMINAL)

    /** Deletes [root]'s copies (the mount turned off, the workspace deleted), its lookups' too. */
    fun drop(root: String) = synchronized(lock) {
        deleteCopy(File(copies, root).toPath())
        deleteCopy(File(copies, root + LOOKUP).toPath())
        deleteCopy(File(copies, root + TERMINAL).toPath())
    }

    /** Z1-C m8: deletes the copies of every workspace not in [roots] (one a restore removed). */
    fun dropAllExcept(roots: Set<String>) = synchronized(lock) {
        // A workspace's own name has no `~` in it (WorkspaceManager's root names), so the part before it is the root.
        copies.listFiles().orEmpty().filter { it.name.substringBefore('~') !in roots }.forEach { deleteCopy(it.toPath()) }
    }

    /** [entries] that are plain files inside [source] (no link, no path out of it), in a stable order. */
    private fun inSource(entries: List<Pair<String, File>>): List<Pair<String, File>> {
        val base = source.canonicalFile
        return entries.filter { (relative, file) ->
            relative.isNotBlank() && '/' !in relative && relative != "." && relative != ".." &&
                !Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() <= maxFileBytes &&
                file.canonicalFile.parentFile == base
        }.distinctBy { it.first }.sortedBy { it.first }
    }

    /** [source]'s files to copy, by path under it, in a stable order; links and what is too big are skipped. */
    private fun wanted(): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        // C review m5: the walk itself stops at the caps, not just the copy.
        var seen = 0
        var size = 0L
        fun walk(dir: File, prefix: String, depth: Int) {
            // Wave 5, I4: newest first, so a spill just written is never the one the caps leave out.
            // Wave 7: each file's time is read once, not on every comparison (slow on FUSE).
            val children = dir.listFiles()?.map { it to it.lastModified() }
                ?.sortedWith(compareByDescending<Pair<File, Long>> { it.second }.thenBy { it.first.name })?.map { it.first } ?: return
            for (child in children) {
                if (out.size >= maxFiles || size > maxTotalBytes || ++seen > maxFiles * 4) return
                if (Files.isSymbolicLink(child.toPath())) continue
                val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                when {
                    child.isDirectory -> if (depth < maxDepth) walk(child, relative, depth + 1)
                    child.isFile && child.length() <= maxFileBytes -> {
                        out += relative to child
                        size += child.length()
                    }
                }
            }
        }
        walk(source, "", 0)
        return out
    }

    /**
     * Hard-links [target] to the same file in [previous] when it is a plain file there, reached
     * through real folders only, with [file]'s size and time. False when it is not (then it is copied).
     */
    private fun linkUnchanged(previous: File?, relative: String, file: File, target: File): Boolean {
        if (previous == null) return false
        var path = previous.toPath()
        val parts = relative.split('/')
        for (part in parts.dropLast(1)) {
            path = path.resolve(part)
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
        }
        path = path.resolve(parts.last())
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attributes.size() != file.length() || attributes.lastModifiedTime().toMillis() != file.lastModified()) return false
        val key = attributes.fileKey()
        // Wave 5, I4: judged before linking: the link itself moves the file's ctime, which read as
        // tampering and made every copy a full one.
        if (tampered(previous, path)) return false
        return try {
            val from = System.currentTimeMillis()
            linker(target.toPath(), path)
            val linked = from..System.currentTimeMillis()
            // C review m4: a command could swap a link in between the check and the link: keep
            // the new name only if it is that same plain file, else copy from his folder.
            val made = Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val same = made.isRegularFile && if (key != null) {
                made.fileKey() == key
            } else {
                // No file key on this file system: still a plain file where it was, and the same file.
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(target.toPath(), path)
            }
            // Wave 7: a rewrite in place keeps the file key, so what it moves is read again after the
            // link: the size and time against his file, and the ctime, which only the link may have moved.
            val unchanged = same && made.size() == file.length() && made.lastModifiedTime().toMillis() == file.lastModified() &&
                !tampered(previous, path, linked)
            if (!unchanged) {
                Files.deleteIfExists(target.toPath())
                false
            } else {
                true
            }
        } catch (e: IOException) {
            System.err.println("WorkspaceDownloadFolder: copying $relative instead of linking: ${e.message}")
            false
        } catch (e: UnsupportedOperationException) {
            System.err.println("WorkspaceDownloadFolder: no hard links here, copying $relative: ${e.message}")
            false
        }
    }

    /**
     * C review m4: whether a command changed [path] in the copy it was given after that copy was
     * made (chmod u+w, a rewrite, touch -r all move the file's ctime past the copy's own newest
     * ctime, which is kept beside it, out of the command's sight). Where ctime can't be read it
     * counts as changed.
     * Wave 7: after a link made in [linked] (ms), a ctime within it (give or take the file system
     * clock's coarseness) is the link's own; any other change since the copy was done counts.
     */
    private fun tampered(previous: File, path: Path, linked: LongRange? = null): Boolean {
        val done = File(previous.parentFile, previous.name + DONE).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: return true
        val ctime = ctimeMillis(path) ?: return true
        if (ctime <= done) return false
        return linked == null || ctime < linked.first - CLOCK_SLACK_MS || ctime > linked.last + CLOCK_SLACK_MS
    }

    /** [path]'s ctime in ms, from [ctimeOf] or the file system; null where it can't be read. */
    private fun ctimeMillis(path: Path): Long? = ctimeOf?.invoke(path) ?: try {
        (Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) as? java.nio.file.attribute.FileTime)?.toMillis()
    } catch (e: UnsupportedOperationException) {
        noCtime(e)
    } catch (e: IllegalArgumentException) {
        noCtime(e)
    } catch (e: IOException) {
        System.err.println("WorkspaceDownloadFolder: ctime unreadable, copying afresh: ${e.message}")
        null
    }

    /** The newest ctime among [generation]'s files, or null when any is unreadable (or there are none). */
    private fun newestCtime(generation: File): Long? {
        var newest: Long? = null
        var unreadable = false
        Files.walkFileTree(generation.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val ctime = ctimeMillis(file)
                if (ctime == null) {
                    unreadable = true
                    return FileVisitResult.TERMINATE
                }
                newest = maxOf(newest ?: ctime, ctime)
                return FileVisitResult.CONTINUE
            }
        })
        return if (unreadable) null else newest
    }

    /**
     * Waits (at most [CLOCK_WAIT_MAX_MS]) until the file clock reads past [newest]: [probe] is
     * re-stamped until its own ctime is newer. Usually a single tick (a few ms).
     */
    private fun awaitFileClockPast(probe: Path, newest: Long) {
        val deadline = System.currentTimeMillis() + CLOCK_WAIT_MAX_MS
        while (true) {
            val now = ctimeMillis(probe) ?: return
            if (now > newest) return
            if (System.currentTimeMillis() > deadline) {
                System.err.println("WorkspaceDownloadFolder: the file clock did not pass the copy's stamp in time")
                return
            }
            Thread.sleep(1)
            probe.toFile().setLastModified(System.currentTimeMillis())
        }
    }

    @Volatile
    private var ctimeMissingLogged = false

    /** This file system has no ctime view: every file is copied afresh (logged once). */
    private fun noCtime(e: Exception): Long? {
        if (!ctimeMissingLogged) {
            ctimeMissingLogged = true
            System.err.println("WorkspaceDownloadFolder: no ctime on this file system, copying afresh: ${e.message}")
        }
        return null
    }

    private fun generations(dir: File): List<File> =
        dir.listFiles()?.filter {
            it.name.startsWith(GENERATION) && !it.name.endsWith(DONE) && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
            ?.sortedBy { it.name.removePrefix(GENERATION).toLongOrNull() ?: 0L }.orEmpty()

    private fun newGeneration(dir: File): File {
        var stamp = System.currentTimeMillis()
        while (true) {
            val next = File(dir, "$GENERATION$stamp")
            if (next.mkdir()) return next
            stamp++
        }
    }

    /** Deletes a copy without following any link in it; a read-only file is made writable first where the OS needs it. */
    private fun deleteCopy(start: Path) {
        if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) return
        fun remove(path: Path, regular: Boolean) {
            try {
                Files.deleteIfExists(path)
            } catch (e: IOException) {
                // Windows will not delete a read-only file; Android deletes it as it is.
                if (regular && path.toFile().setWritable(true)) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (again: IOException) {
                        System.err.println("WorkspaceDownloadFolder: could not delete $path: ${again.message}")
                    }
                } else {
                    System.err.println("WorkspaceDownloadFolder: could not delete $path: ${e.message}")
                }
            }
        }
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                remove(file, attrs.isRegularFile)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                remove(file, false)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                remove(dir, false)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private companion object {
        const val GENERATION = "gen-"
        const val DONE = ".done"
        const val LOOKUP = "~lookup"
        const val TERMINAL = "~terminal"
        /** How far a file system's timestamps may trail the wall clock (a coarse kernel tick). */
        const val CLOCK_SLACK_MS = 50L
        /** The longest a copy waits for the file clock to pass its stamp. */
        const val CLOCK_WAIT_MAX_MS = 100L
    }
}
