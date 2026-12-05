package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPOutputStream

class RootfsInstallerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `a rootfs without bash is not ready`() {
        // The runner execs /bin/bash; a rootfs with only sh (Alpine) read as ready and every
        // command then failed.
        val manager = WorkspaceManager(tmp.newFolder("ws"))
        val root = "w"
        manager.ensureWorkspace(root)
        val bin = File(manager.linuxDir(root), "bin").apply { mkdirs() }
        File(bin, "sh").writeText("#!")
        assertFalse("sh alone cannot run the runner's /bin/bash", manager.hasRootfs(root))

        File(bin, "bash").writeText("#!")
        assertTrue(manager.hasRootfs(root))

        // A guest's absolute link only resolves inside the guest; on the host it dangles.
        File(bin, "bash").delete()
        val linked = try {
            Files.createSymbolicLink(File(bin, "bash").toPath(), Paths.get("/usr/bin/bash5-only-in-the-guest"))
            true
        } catch (e: Exception) {
            false
        }
        Assume.assumeTrue("symlinks cannot be created here", linked)
        assertTrue("bash as an absolute guest symlink still counts", manager.hasRootfs(root))
    }

    @Test
    fun `extract skips OTHER entry data exactly once`() {
        // OTHER 条目 (如 GNU sparse) 带 size>0 数据区, 双重 skip 会让后续 header 错位
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("a.txt", '0', "hello".toByteArray())
            out.writeTarEntry("sparse.bin", 'S', ByteArray(700) { 1 })
            out.writeTarEntry("b.txt", '0', "world".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals("hello", File(target, "a.txt").readText().replace("\r\n", "\n"))
        assertEquals("world", File(target, "b.txt").readText().replace("\r\n", "\n"))
        assertFalse(File(target, "sparse.bin").exists())
    }

    @Test
    fun `extract handles directories and zero size entries`() {
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("dir/", '5', ByteArray(0))
            out.writeTarEntry("dir/file.txt", '0', "content".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals(true, File(target, "dir").isDirectory)
        assertEquals("content", File(target, "dir/file.txt").readText().replace("\r\n", "\n"))
    }

    @Test
    fun `a reinstall removes the old system's links without following them`() {
        // A guest link with an absolute host target (shared storage) was followed by the
        // reinstall's recursive delete, wiping the files behind it.
        val shared = tmp.newFolder("shared")
        File(shared, "photo.jpg").writeText("keep")
        val manager = WorkspaceManager(tmp.newFolder("ws"))
        val root = "w"
        manager.ensureWorkspace(root)
        val linux = manager.linuxDir(root)
        val linked = try {
            Files.createSymbolicLink(File(linux, "sdcard").toPath(), shared.toPath())
            true
        } catch (e: Exception) {
            false
        }
        Assume.assumeTrue("symlinks cannot be created here", linked)

        val archive = java.io.ByteArrayOutputStream().also { bytes ->
            GZIPOutputStream(bytes).use { out ->
                out.writeTarEntry("bin/sh", '0', "#!".toByteArray())
                out.writeTarEntry("bin/bash", '0', "#!".toByteArray())
                out.write(ByteArray(TAR_BLOCK * 2))
            }
        }.toByteArray()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rootfs.tar.gz") { exchange ->
            exchange.sendResponseHeaders(200, archive.size.toLong())
            exchange.responseBody.use { it.write(archive) }
        }
        server.start()
        try {
            RootfsInstaller(manager).install(root, "http://127.0.0.1:${server.address.port}/rootfs.tar.gz")
        } finally {
            server.stop(0)
        }

        assertTrue(File(linux, "bin/bash").exists())
        assertFalse(Files.exists(File(linux, "sdcard").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(shared, "photo.jpg").readText())
    }

    private fun createInstaller() = RootfsInstaller(WorkspaceManager(tmp.newFolder()))

    private fun OutputStream.writeTarEntry(name: String, type: Char, data: ByteArray) {
        val header = ByteArray(TAR_BLOCK)
        name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000755".toByteArray().copyInto(header, 100)
        data.size.toLong().toOctalField().copyInto(header, 124)
        header[156] = type.code.toByte()
        write(header)
        write(data)
        val padding = (TAR_BLOCK - data.size % TAR_BLOCK) % TAR_BLOCK
        write(ByteArray(padding))
    }

    private fun Long.toOctalField(): ByteArray =
        toString(8).padStart(11, '0').toByteArray(Charsets.UTF_8)

    companion object {
        private const val TAR_BLOCK = 512
    }
}
