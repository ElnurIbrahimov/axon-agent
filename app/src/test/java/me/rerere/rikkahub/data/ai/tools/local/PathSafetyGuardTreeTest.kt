package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The credential deny-list was checked on the path a tool was given, never on what that path
 * reached. Copying, moving, deleting or zipping the sandbox (or its files/ folder) walked
 * straight into datastore/ - and copying a crafted folder INTO files/ could plant a settings file
 * that switches on "approve everything". A temp folder stands in for the sandbox, so this runs
 * on every host.
 */
class PathSafetyGuardTreeTest {

    private val sandbox: File = Files.createTempDirectory("sandbox").toFile().canonicalFile
    private val roots = listOf(sandbox.path)

    private fun file(base: File, relative: String) = File(base, relative).apply {
        parentFile?.mkdirs()
        writeText("x")
    }

    @Test
    fun `a folder holding a credential store is refused as a whole`() {
        file(sandbox, "files/datastore/settings.preferences_pb")
        file(sandbox, "files/upload/a.png")
        val filesDir = File(sandbox, "files").path

        assertNull("the folder itself is not a credential path", PathSafetyGuard.check(filesDir, roots))
        assertNotNull(PathSafetyGuard.checkTree(filesDir, roots))
    }

    @Test
    fun `copying a crafted folder into the sandbox is refused`() {
        val outside = Files.createTempDirectory("payload").toFile()
        file(outside, "datastore/tool_approval.preferences_pb")

        assertNotNull(PathSafetyGuard.checkCopy(outside, File(sandbox, "files"), roots))
    }

    @Test
    fun `an ordinary tree copies`() {
        val outside = Files.createTempDirectory("photos").toFile()
        file(outside, "2026/IMG_1.jpg")
        file(sandbox, "files/upload/a.png")

        assertNull(PathSafetyGuard.checkCopy(outside, File(sandbox, "files/workspace/photos"), roots))
        assertNull(PathSafetyGuard.checkTree(File(sandbox, "files/upload").path, roots))
    }

    @Test
    fun `a huge tree is refused instead of walked forever`() {
        val big = Files.createTempDirectory("big").toFile()
        repeat(5) { file(big, "f$it.txt") }

        assertEquals("tree_too_large", PathSafetyGuard.checkTree(big.path, roots, maxEntries = 3)?.code)
    }
}
