package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The file tools' delete floor and the agent trash. Under YOLO delete_file runs unasked, so it
 * refuses the trees the shell floor refuses (shared storage and its main folders, chat
 * attachments) and moves everything else into a 7-day trash instead of erasing it.
 */
class DeleteFloorAndTrashTest {

    @get:Rule val posixPaths = me.rerere.rikkahub.testsupport.PosixPathRule()

    @get:Rule val agentTrash = me.rerere.rikkahub.testsupport.AgentTrashRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private fun invoke(tool: Tool, args: String): JsonObject {
        val text = runBlocking {
            (tool.execute(Json.parseToJsonElement(args)) as List<*>)
                .filterIsInstance<UIMessagePart.Text>()
                .first().text
        }
        return Json.parseToJsonElement(text).jsonObject
    }

    private val sandbox = listOf("/data/user/0/test.pkg")

    // ---------- the floor ----------

    @Test fun `delete_file refuses the camera roll and the other shared folders`() {
        listOf(
            "/sdcard/DCIM",
            "/sdcard/DCIM/",
            "/storage/emulated/0/Pictures",
            "/storage/emulated/0/download",
            "/sdcard/Documents",
            "/sdcard",
            "/storage/emulated/0",
            "/storage/emulated",
        ).forEach { path ->
            val result = invoke(deleteFileTool(), """{"path":"$path","recursive":true}""")
            assertEquals(path, "path_protected", result["error"]?.jsonPrimitive?.content)
        }
    }

    @Test fun `files and folders inside the shared folders stay deletable`() {
        assertNull(PathSafetyGuard.checkDeleteFloor("/sdcard/DCIM/Camera/IMG_1.jpg"))
        assertNull(PathSafetyGuard.checkDeleteFloor("/storage/emulated/0/Download/old.zip"))
        assertNull(PathSafetyGuard.checkDeleteFloor("/sdcard/Download/telegram_inbox"))
    }

    @Test fun `a move cannot carry a shared folder away either`() {
        val dst = tmp.newFolder("out")
        val single = invoke(moveFileTool(), """{"src":"/sdcard/DCIM","dst":"${dst.invariantSeparatorsPath}/dcim"}""")
        assertEquals("path_protected", single["error"]?.jsonPrimitive?.content)

        val batch = invoke(batchMoveTool(), """{"paths":["/sdcard/Pictures"],"dst_dir":"${dst.invariantSeparatorsPath}"}""")
        assertEquals(0, batch["success"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, batch["failed"]?.jsonArray?.size)
    }

    @Test fun `chat attachments and both trash bins are not the agent's to delete`() {
        listOf(
            "/data/user/0/test.pkg/files/upload",
            "/data/user/0/test.pkg/files/upload/photo.jpg",
            "/data/user/0/test.pkg/files/images/a.png",
            "/data/user/0/test.pkg/files/videos/v.mp4",
            "/data/user/0/test.pkg/files/chat-trash/upload/x.jpg",
            "/data/user/0/test.pkg/files/agent-trash/1-2/notes.md",
            "/data/user/0/test.pkg/files/workspace",
            "/data/user/0/test.pkg/files",
            "/data/user/0/test.pkg",
        ).forEach { path ->
            assertEquals(path, "path_protected", PathSafetyGuard.checkDeleteFloor(path, sandbox)?.code)
        }
        // The agent's own notes stay its to tidy.
        assertNull(PathSafetyGuard.checkDeleteFloor("/data/user/0/test.pkg/files/workspace/notes.md", sandbox))
    }

    @Test fun `an item may be moved back out of the agent trash, the trash itself may not`() {
        assertNull(PathSafetyGuard.checkDeleteFloor("/data/user/0/test.pkg/files/agent-trash/1-2/notes.md", sandbox, moveSource = true))
        assertNotNull(PathSafetyGuard.checkDeleteFloor("/data/user/0/test.pkg/files/agent-trash", sandbox, moveSource = true))
    }

    // ---------- the trash ----------

    @Test fun `delete_file moves a file into the trash instead of erasing it`() {
        val f = tmp.newFile("report.txt").apply { writeText("keep me") }
        val result = invoke(deleteFileTool(), """{"path":"${f.invariantSeparatorsPath}"}""")

        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(f.exists())
        val landed = File(result["trash_path"]!!.jsonPrimitive.content)
        assertTrue(landed.path.startsWith(agentTrash.trash.path))
        assertEquals("keep me", landed.readText(Charsets.UTF_8))
    }

    @Test fun `a recursive delete keeps the whole folder in the trash`() {
        val dir = tmp.newFolder("project")
        File(dir, "a.txt").writeText("a")
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.txt").writeText("b")
        val result = invoke(deleteFileTool(), """{"path":"${dir.invariantSeparatorsPath}","recursive":true}""")

        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(dir.exists())
        val landed = File(result["trash_path"]!!.jsonPrimitive.content)
        assertEquals("b", File(landed, "sub/b.txt").readText(Charsets.UTF_8))
        assertEquals(4, result["deleted_count"]?.jsonPrimitive?.intOrNull)
    }

    @Test fun `batch_delete moves into the trash too`() {
        val a = tmp.newFile("x1.txt").apply { writeText("1") }
        val res = invoke(batchDeleteTool(), """{"paths":["${a.invariantSeparatorsPath}"]}""")

        assertEquals(1, res["success"]?.jsonPrimitive?.intOrNull)
        assertFalse(a.exists())
        val kept = agentTrash.trash.walkTopDown().filter { it.isFile && it.name == "x1.txt" }.toList()
        assertEquals(1, kept.size)
    }

    @Test fun `keepBeforeReplace copies, leaves the original, and returns null for a missing file`() {
        val notes = tmp.newFile("notes.txt").apply { writeText("his draft") }

        val landed = AgentTrash.keepBeforeReplace(notes)

        assertNotNull(landed)
        assertEquals("notes.txt", landed!!.name)
        assertEquals("his draft", landed.readText(Charsets.UTF_8))
        assertEquals(agentTrash.trash.absoluteFile, landed.parentFile!!.parentFile!!.absoluteFile)
        assertEquals("the original stays until the tool replaces it", "his draft", notes.readText(Charsets.UTF_8))
        assertNull(AgentTrash.keepBeforeReplace(File(tmp.root, "missing.txt")))
    }

    @Test fun `the sweep empties only buckets older than seven days`() {
        val now = 100L * 24 * 60 * 60 * 1000
        val old = File(agentTrash.trash, "${now - AgentTrash.KEEP_MS - 1}-1").apply { mkdirs() }
        File(old, "gone.txt").writeText("x")
        val fresh = File(agentTrash.trash, "${now - 60_000}-2").apply { mkdirs() }
        File(fresh, "kept.txt").writeText("y")

        assertEquals(1, AgentTrash.purgeExpired(now))
        assertFalse(old.exists())
        assertTrue(File(fresh, "kept.txt").exists())
    }
}
