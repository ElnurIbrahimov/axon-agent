package me.rerere.rikkahub.data.ai.tools

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I6 - pins the parallelSafe metadata contract across the tool catalog.
 *
 * The invariant (Tool.kt KDoc): parallelSafe is true only for pure, idempotent, non-UI,
 * non-approval reads. The approval flow and the parallel batch condition are mutually
 * exclusive by design - GenerationLoop breaks the turn for any call whose runtime
 * needsApproval is true (including per-assistant overrides), so a batch member was always
 * approved-or-free at entry. What must never happen is the STATIC contradiction: an
 * ALWAYS_ASK-tier tool declaring parallelSafe = true.
 *
 * Scans every Tool(...) declaration under src/main/java: each declaration chunk is
 * attributed by its `name = "..."` line; any chunk with parallelSafe = true must resolve
 * ToolApprovalDefaults.requiresApproval(name) == false.
 */
class ParallelSafeCandidatesTest {

    /** The read set swept in I6.1 - every member must stay marked. (get_location left it when it
     *  started asking every time: an approval-gated tool cannot ride a parallel batch.) */
    private val sweptReadSet = listOf(
        "get_time_info", "get_battery_status", "get_wifi_info", "get_telephony_info",
        "get_storage_info", "list_storage_volumes", "list_sensors", "read_sensor",
        "get_brightness", "get_volume", "get_audio_info", "list_jobs", "list_ssh_hosts",
        "whisper_status", "get_media_status", "get_weather",
        "list_zip_contents", "workspace_read_file", "workspace_read_folder",
        "workspace_background_status", "skill_get_content", "keystore_list_keys",
    )

    /** The second-wave set swept in I6.2 (privacy reads + remaining verified candidates). */
    private val secondWaveSet = listOf(
        "list_installed_apps", "list_app_activities", "notification_status",
        "telegram_status", "telegram_get_commands", "video_generation_status",
        "keyboard_editor_info",
    )

    private data class Declaration(val file: String, val name: String, val chunk: String)

    /** name -> literal, for declarations that reference a `const val` instead of a literal. */
    private val stringConstants: Map<String, String> by lazy {
        val map = mutableMapOf<String, String>()
        File("src/main/java").walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            Regex("const val ([A-Za-z_0-9]+)(?::\\s*String)?\\s*=\\s*\"([^\"]+)\"")
                .findAll(f.readText().replace("\r\n", "\n"))
                .forEach { m -> map[m.groupValues[1]] = m.groupValues[2] }
        }
        map
    }

    /** `name = "x"` or `name = SOME_CONST` (resolved), first hit inside [chunk]. */
    private fun nameOf(chunk: String): String? {
        Regex("name = \"([a-z_0-9]+)\"").find(chunk)?.let { return it.groupValues[1] }
        Regex("name = ([A-Za-z_][A-Za-z0-9_]*)\\b").find(chunk)?.let { m ->
            stringConstants[m.groupValues[1]]?.let { return it }
        }
        return null
    }

    private fun chunksOf(file: File): List<String> {
        val text = file.readText().replace("\r\n", "\n")
        val starts = mutableListOf<Int>()
        var idx = text.indexOf("Tool(")
        while (idx >= 0) {
            starts += idx
            idx = text.indexOf("Tool(", idx + 1)
        }
        return starts.mapIndexed { i, start ->
            val end = if (i + 1 < starts.size) starts[i + 1] else text.length
            text.substring(start, end)
        }
    }

    private fun scanDeclarations(): List<Declaration> {
        val root = File("src/main/java")
        assertTrue("src/main/java missing - test working dir assumption broke", root.exists())
        val out = mutableListOf<Declaration>()
        root.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            chunksOf(f).forEach { chunk ->
                val name = nameOf(chunk) ?: return@forEach
                out += Declaration(f.relativeTo(root).path, name, chunk)
            }
        }
        return out
    }

    @Test
    fun `swept read set is marked parallelSafe`() {
        val declarations = scanDeclarations().associateBy { it.name }
        sweptReadSet.forEach { name ->
            val decl = declarations[name]
            assertTrue("expected a declaration for $name", decl != null)
            assertTrue(
                "$name must declare parallelSafe = true (I6 sweep)",
                decl!!.chunk.contains("parallelSafe = true"),
            )
        }
    }

    @Test
    fun `second wave set is marked parallelSafe`() {
        val declarations = scanDeclarations().associateBy { it.name }
        secondWaveSet.forEach { name ->
            val decl = declarations[name]
            assertTrue("expected a declaration for $name", decl != null)
            assertTrue(
                "$name must declare parallelSafe = true (I6.2 sweep)",
                decl!!.chunk.contains("parallelSafe = true"),
            )
        }
    }

    @Test
    fun `no approval-gated tool declares parallelSafe`() {
        val byName = scanDeclarations().groupBy { it.name }
        byName.forEach { (name, decls) ->
            if (decls.any { it.chunk.contains("parallelSafe = true") }) {
                assertFalse(
                    "$name is parallelSafe but sits in the ALWAYS_ASK tier - the approval " +
                        "flow and the parallel batch condition are mutually exclusive",
                    ToolApprovalDefaults.requiresApproval(name),
                )
            }
        }
    }

    @Test
    fun `known keeps stay sequential`() {
        val declarations = scanDeclarations().associateBy { it.name }
        // deep_research (long-running pipeline), tool_search (catalog mutation for the
        // turn), calendar_query/read_file/get_job_history/keyboard_read_field/nfc_read_tag/
        // ssh_forget_host_key (ALWAYS_ASK - approval flow excludes the batch by design),
        // list_granted_directories (reconcile() can write).
        listOf(
            "deep_research", "tool_search", "calendar_query", "read_file", "get_job_history",
            "list_granted_directories", "keyboard_read_field", "nfc_read_tag", "ssh_forget_host_key",
        ).forEach { name ->
            val decl = declarations[name]
            assertTrue("expected a declaration for $name", decl != null)
            assertFalse(
                "$name must stay parallelSafe = false",
                decl!!.chunk.contains("parallelSafe = true"),
            )
        }
    }

    @Test
    fun `every parallelSafe declaration is attributable to a tool name`() {
        // Guard against silently skipping declarations the scanner cannot name - an
        // unattributable parallelSafe = true would dodge the invariant above.
        val root = File("src/main/java")
        var unattributable = 0
        root.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            chunksOf(f).forEach { chunk ->
                if (chunk.contains("parallelSafe = true") && nameOf(chunk) == null) {
                    unattributable++
                    println("unattributable parallelSafe=true in ${f.path}")
                }
            }
        }
        assertTrue("found $unattributable unattributable parallelSafe = true declaration(s)", unattributable == 0)
    }
}
